#!/usr/bin/env bash
# ShoFast yt-dlp Maintenance Script (Non-Root PYTHONPATH Override or GHCR Image Pull)
#
# Usage:
#   ./deploy/update_ytdlp.sh                  # Fast hot-update yt-dlp into mounted /app/ytdlp_override (no rebuild)
#   ./deploy/update_ytdlp.sh --image          # Pull updated GHCR backend image and recreate api container
#   ./deploy/update_ytdlp.sh --image --clear-override  # Pull GHCR image and clear override so pinned yt-dlp is used
#   ./deploy/update_ytdlp.sh --rollback-override       # Clear /app/ytdlp_override to revert to image's pinned yt-dlp
#
# Recommended weekly cron (Sunday 04:00 WIB / Saturday 21:00 UTC):
#   0 21 * * 6 /opt/shofast/deploy/update_ytdlp.sh >> /var/log/shofast-ytdlp.log 2>&1

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_FILE="${SHOFAST_ENV_FILE:-$SCRIPT_DIR/.env}"
COMPOSE_FILE="${SHOFAST_COMPOSE_FILE:-$SCRIPT_DIR/docker-compose.prod.yml}"
OVERRIDE_DIR="/app/ytdlp_override"
HEALTH_WAIT_SECONDS="${HEALTH_WAIT_SECONDS:-30}"
MODE="fast"
CLEAR_OVERRIDE=false

for arg in "$@"; do
    case "$arg" in
        --fast)
            MODE="fast"
            ;;
        --image)
            MODE="image"
            ;;
        --clear-override)
            CLEAR_OVERRIDE=true
            ;;
        --rollback-override)
            MODE="rollback"
            ;;
        -h|--help)
            echo "Usage: $0 [--fast | --image [--clear-override] | --rollback-override]"
            echo "Environment overrides: SHOFAST_ENV_FILE, SHOFAST_COMPOSE_FILE, HEALTH_WAIT_SECONDS"
            exit 0
            ;;
        *)
            echo "ERROR: Unknown argument: $arg" >&2
            exit 2
            ;;
    esac
done

compose_cmd() {
    if [ -f "$ENV_FILE" ]; then
        docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" "$@"
    else
        docker compose -f "$COMPOSE_FILE" "$@"
    fi
}

print_version() {
    compose_cmd exec -T api python -m yt_dlp --version
}

wait_for_health() {
    local waited=0
    while [ "$waited" -lt "$HEALTH_WAIT_SECONDS" ]; do
        if compose_cmd exec -T api curl -fsS http://localhost:8000/health >/dev/null 2>&1; then
            echo "[$(date -u +%FT%TZ)] Healthcheck OK (/health after ${waited}s)."
            return 0
        fi
        sleep 2
        waited=$((waited + 2))
    done
    echo "ERROR: API failed to become healthy within ${HEALTH_WAIT_SECONDS}s." >&2
    return 1
}

clear_override_dir() {
    compose_cmd exec -T api sh -eu -c 'find "$1" -mindepth 1 -maxdepth 1 -exec rm -rf {} +' _ "$OVERRIDE_DIR"
}

echo "[$(date -u +%FT%TZ)] Mode: $MODE"

case "$MODE" in
    fast)
        BEFORE_VER="$(print_version || echo unknown)"
        echo "[$(date -u +%FT%TZ)] Current yt-dlp version: $BEFORE_VER"
        echo "[$(date -u +%FT%TZ)] Staging fresh yt-dlp into writable PYTHONPATH volume ($OVERRIDE_DIR) as non-root appuser..."
        # Install into a clean staging dir first so interrupted downloads never corrupt active yt-dlp
        # and stale .dist-info directories never accumulate across repeated upgrades.
        compose_cmd exec -T api sh -eu -c '
            OVERRIDE="$1"
            STAGE_DIR="$OVERRIDE/.staging_new"
            rm -rf "$STAGE_DIR"
            mkdir -p "$STAGE_DIR"
            cleanup() { rm -rf "$STAGE_DIR"; }
            trap cleanup EXIT
            python -m pip install --no-cache-dir --no-deps --target "$STAGE_DIR" yt-dlp
            PYTHONPATH="$STAGE_DIR" python -m yt_dlp --version >/dev/null
            find "$OVERRIDE" -mindepth 1 -maxdepth 1 ! -name ".staging_new" -exec rm -rf {} +
            find "$STAGE_DIR" -mindepth 1 -maxdepth 1 -exec mv {} "$OVERRIDE/" \;
            rmdir "$STAGE_DIR"
            trap - EXIT
        ' _ "$OVERRIDE_DIR"
        AFTER_VER="$(print_version)"
        echo "[$(date -u +%FT%TZ)] Updated yt-dlp version: $AFTER_VER"
        wait_for_health
        ;;

    image)
        echo "[$(date -u +%FT%TZ)] Pulling latest configured GHCR backend image..."
        compose_cmd pull api
        compose_cmd up -d --no-deps api
        if [ "$CLEAR_OVERRIDE" = true ]; then
            echo "[$(date -u +%FT%TZ)] Clearing $OVERRIDE_DIR so image-pinned yt-dlp takes precedence..."
            clear_override_dir
        fi
        wait_for_health
        AFTER_VER="$(print_version)"
        echo "[$(date -u +%FT%TZ)] Active yt-dlp version after image pull: $AFTER_VER"
        ;;

    rollback)
        echo "[$(date -u +%FT%TZ)] Clearing $OVERRIDE_DIR to revert to image-pinned yt-dlp..."
        clear_override_dir
        AFTER_VER="$(print_version)"
        echo "[$(date -u +%FT%TZ)] Reverted yt-dlp version: $AFTER_VER"
        wait_for_health
        ;;
esac
