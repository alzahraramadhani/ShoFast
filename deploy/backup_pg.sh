#!/usr/bin/env bash
# ShoFast Daily PostgreSQL Backup Script (Managed PostgreSQL or --profile local-postgres)
#
# Usage:
#   ./deploy/backup_pg.sh [--local-postgres]
#
# Recommended cron (daily at 03:00 WIB / 20:00 UTC):
#   0 20 * * * /opt/shofast/deploy/backup_pg.sh >> /var/log/shofast-backup.log 2>&1

set -euo pipefail
umask 077

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ENV_FILE="${SHOFAST_ENV_FILE:-$SCRIPT_DIR/.env}"
COMPOSE_FILE="${SHOFAST_COMPOSE_FILE:-$SCRIPT_DIR/docker-compose.prod.yml}"
BACKUP_DIR="${BACKUP_DIR:-/var/backups/shofast}"
RETENTION_DAYS="${RETENTION_DAYS:-14}"
USE_LOCAL_POSTGRES=false

for arg in "$@"; do
    case "$arg" in
        --local-postgres)
            USE_LOCAL_POSTGRES=true
            ;;
        -h|--help)
            echo "Usage: $0 [--local-postgres]"
            echo "Environment overrides: SHOFAST_ENV_FILE, SHOFAST_COMPOSE_FILE, BACKUP_DIR, RETENTION_DAYS"
            exit 0
            ;;
        *)
            echo "ERROR: Unknown argument: $arg" >&2
            exit 2
            ;;
    esac
done

if [ ! -f "$ENV_FILE" ]; then
    echo "ERROR: Environment file not found: $ENV_FILE" >&2
    exit 1
fi

# Safely load required variables without executing arbitrary shell expressions
read_env_var() {
    local key="$1"
    local line
    line="$(grep -E "^[[:space:]]*${key}=" "$ENV_FILE" | tail -n 1 || true)"
    line="${line%$'\r'}"
    line="${line#*=}"
    line="${line%\"}"
    line="${line#\"}"
    line="${line%\'}"
    line="${line#\'}"
    printf '%s' "$line"
}

DATABASE_URL_RAW="$(read_env_var DATABASE_URL)"
POSTGRES_USER_VAL="$(read_env_var POSTGRES_USER)"
POSTGRES_DB_VAL="$(read_env_var POSTGRES_DB)"
POSTGRES_USER_VAL="${POSTGRES_USER_VAL:-shofast}"
POSTGRES_DB_VAL="${POSTGRES_DB_VAL:-shofast}"

mkdir -p "$BACKUP_DIR"
TIMESTAMP="$(date -u +%Y%m%dT%H%M%SZ)"
OUT_FILE="$BACKUP_DIR/shofast_pg_${TIMESTAMP}.sql.gz"
TMP_FILE="${OUT_FILE}.tmp"

cleanup_tmp() {
    rm -f "$TMP_FILE"
}
trap cleanup_tmp EXIT

echo "[$(date -u +%FT%TZ)] Starting ShoFast PostgreSQL backup..."

if [ "$USE_LOCAL_POSTGRES" = true ] || [[ "$DATABASE_URL_RAW" == *"@postgres:"* ]] || [[ "$DATABASE_URL_RAW" == *"@postgres/"* ]]; then
    echo "[$(date -u +%FT%TZ)] Mode: local-postgres Docker service"
    docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" --profile local-postgres exec -T postgres \
        pg_dump -U "$POSTGRES_USER_VAL" -d "$POSTGRES_DB_VAL" --no-owner --no-privileges \
        | gzip -9 > "$TMP_FILE"
else
    if [ -z "$DATABASE_URL_RAW" ]; then
        echo "ERROR: DATABASE_URL is empty in $ENV_FILE" >&2
        exit 1
    fi
    # Normalize SQLAlchemy asyncpg driver URI to standard libpq URI for pg_dump
    PG_DUMP_URI="${DATABASE_URL_RAW/postgresql+asyncpg:\/\//postgresql://}"
    PG_DUMP_URI="${PG_DUMP_URI/postgres+asyncpg:\/\//postgresql://}"
    echo "[$(date -u +%FT%TZ)] Mode: Managed PostgreSQL (TLS)"

    if command -v pg_dump >/dev/null 2>&1; then
        pg_dump --no-owner --no-privileges --dbname="$PG_DUMP_URI" | gzip -9 > "$TMP_FILE"
    else
        docker run --rm -e PG_DUMP_URI="$PG_DUMP_URI" postgres:16-alpine \
            sh -c 'pg_dump --no-owner --no-privileges --dbname="$PG_DUMP_URI"' \
            | gzip -9 > "$TMP_FILE"
    fi
fi

# Verify archive integrity before finalizing
gzip -t "$TMP_FILE"
if [ ! -s "$TMP_FILE" ]; then
    echo "ERROR: Backup file is empty." >&2
    exit 1
fi

mv "$TMP_FILE" "$OUT_FILE"
chmod 600 "$OUT_FILE"
(cd "$BACKUP_DIR" && sha256sum "$(basename "$OUT_FILE")" > "$(basename "$OUT_FILE").sha256")
chmod 600 "${OUT_FILE}.sha256"

# Prune backups older than RETENTION_DAYS
find "$BACKUP_DIR" -maxdepth 1 -type f \( -name "shofast_pg_*.sql.gz" -o -name "shofast_pg_*.sql.gz.sha256" \) \
    -mtime +"$RETENTION_DAYS" -delete

SIZE_HUMAN="$(du -h "$OUT_FILE" | cut -f1)"
echo "[$(date -u +%FT%TZ)] Backup completed: $OUT_FILE ($SIZE_HUMAN). Retention: ${RETENTION_DAYS} days."
