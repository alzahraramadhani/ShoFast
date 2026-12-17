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
COMPOSE_FILE="${SHOFAST_COMPOSE_FILE:-$SCRIPT_DIR/docker-compose.prod.yml}"
OVERRIDE_DIR="/app/ytdlp_override"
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
            exit 0
            ;;
        *)
            echo "ERROR: Unknown argument: $arg" >&2
            exit 2
            ;;
    esac
done

compose_cmd() {
    docker compose -f "$COMPOSE_FILE" "$@"
}

print_version() {
    compose_cmd exec -T api python -m yt_dlp --version
}

verify_health() {
    compose_cmd exec -T api curl -fsS http://localhost:8000/health >/dev/null
    echo "[$(date -u +%FT%TZ)] Healthcheck OK (/health)."
}

echo "[$(date -u +%FT%TZ)] Mode: $MODE"

case "$MODE" in
    fast)
        BEFORE_VER="$(print_version || echo unknown)"
        echo "[$(date -u +%FT%TZ)] Current yt-dlp version: $BEFORE_VER"
        echo "[$(date -u +%FT%TZ)] Upgrading yt-dlp into writable PYTHONPATH volume ($OVERRIDE_DIR) as non-root appuser..."
        compose_cmd exec -T api python -m pip install \
            --no-cache-dir \
            --no-deps \
            --upgrade \
            --target "$OVERRIDE_DIR" \
            yt-dlp
        AFTER_VER="$(print_version)"
        echo "[$(date -u +%FT%TZ)] Updated yt-dlp version: $AFTER_VER"
        verify_health
        ;;

    image)
        echo "[$(date -u +%FT%TZ)] Pulling latest configured GHCR backend image..."
        compose_cmd pull api
        compose_cmd up -d --no-deps api
        if [ "$CLEAR_OVERRIDE" = true ]; then
            echo "[$(date -u +%FT%TZ)] Clearing $OVERRIDE_DIR so image-pinned yt-dlp takes precedence..."
            compose_cmd exec -T api sh -c "rm -rf ${OVERRIDE_DIR:?}/*"
        fi
        sleep 3
        AFTER_VER="$(print_version)"
        echo "[$(date -u +%FT%TZ)] Active yt-dlp version after image pull: $AFTER_VER"
        verify_health
        ;;

    rollback)
        echo "[$(date -u +%FT%TZ)] Clearing $OVERRIDE_DIR to revert to image-pinned yt-dlp..."
        compose_cmd exec -T api sh -c "rm -rf ${OVERRIDE_DIR:?}/*"
        AFTER_VER="$(print_version)"
        echo "[$(date -u +%FT%TZ)] Reverted yt-dlp version: $AFTER_VER"
        verify_health
        ;;
esac
