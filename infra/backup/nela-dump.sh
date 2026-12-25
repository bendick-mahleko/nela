#!/usr/bin/env bash
# Nightly logical backup of the nela database alone (ADR 0013), on the database server. The whole
# cluster, nela included, is also in ERIKA's pgBackRest backup (WAL + nightly full); this dump lets
# NELA be restored on its own without touching ERIKA.
#
#   nela-dump.sh            (systemd: nela-pg-dump.timer, 02:30)
#
# The dump is encrypted with age for NELA_BACKUP_AGE_RECIPIENT before it leaves the server and is
# copied with rclone to NELA_BACKUP_REMOTE (a bucket in the second data centre). Daily dumps are kept
# 35 days, the first of each month 13 months.
set -euo pipefail

: "${NELA_BACKUP_AGE_RECIPIENT:?age public key (age1...)}"
: "${NELA_BACKUP_REMOTE:?rclone remote and path, e.g. backup-hel1:nela-backups/pg}"
COMPOSE_DIR="${ERIKA_COMPOSE_DIR:-/opt/erika}"
TEXTFILE_DIR="${NELA_TEXTFILE_DIR:-/var/lib/node_exporter/textfile}"
WORK_DIR="${NELA_BACKUP_WORK_DIR:-/var/backups/nela}"

# shellcheck source=nela-metrics.sh
source "$(dirname "$0")/nela-metrics.sh"

start=$(date +%s)
status=0
stamp=$(date -u +%Y-%m-%dT%H%M%SZ)
file="$WORK_DIR/nela-$stamp.dump.age"
mkdir -p "$WORK_DIR"
trap 'rm -f "$file"' EXIT

{
  docker compose --project-directory "$COMPOSE_DIR" exec -T -u postgres postgres \
    pg_dump --format=custom --compress=6 --dbname=nela |
    age --recipient "$NELA_BACKUP_AGE_RECIPIENT" > "$file"
  [[ -s "$file" ]]
  rclone copyto "$file" "$NELA_BACKUP_REMOTE/daily/nela-$stamp.dump.age"
  if [[ "$(date -u +%d)" == "01" ]]; then
    rclone copyto "$file" "$NELA_BACKUP_REMOTE/monthly/nela-$stamp.dump.age"
  fi
  rclone delete --min-age 35d "$NELA_BACKUP_REMOTE/daily"
  rclone delete --min-age 400d "$NELA_BACKUP_REMOTE/monthly"
} || status=$?

write_nela_metrics "$TEXTFILE_DIR" pg_dump "$status" "$start"
if [[ $status -ne 0 ]]; then
  echo "nela dump failed with exit code $status" >&2
  exit "$status"
fi
echo "nela dump $stamp finished in $(($(date +%s) - start)) s"
