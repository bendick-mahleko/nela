#!/usr/bin/env bash
# Restore drill for the nela database on its own (NF-05, MVP acceptance item; runbook in
# docs/ops/production.md). Restores a dump into a NEW, throw-away PostgreSQL container and checks it;
# the running database is never touched.
#
#   nela-restore-drill.sh --dump FILE.dump.age --identity KEY.txt     (a dump from nela-dump.sh)
#   nela-restore-drill.sh --latest                                    (newest dump from NELA_BACKUP_REMOTE)
#   nela-restore-drill.sh --local                                     (rehearsal: dump the local stack's nela)
#
# Checks: pg_restore finishes without errors; the Flyway history ends with the same version as the
# source; every account table exists with row-level security enabled; row counts match the source
# (--local) or meet infra/backup/nela-expect.txt. Writes nela_restore_drill_* metrics.
set -euo pipefail

MODE=""
DUMP=""
IDENTITY="${NELA_BACKUP_AGE_IDENTITY:-}"
IMAGE="${NELA_DRILL_POSTGRES_IMAGE:-postgres:16.15-alpine}"
TEXTFILE_DIR="${NELA_TEXTFILE_DIR:-/var/lib/node_exporter/textfile}"
EXPECT="$(dirname "$0")/nela-expect.txt"

while [[ $# -gt 0 ]]; do
  case "$1" in
    --dump) MODE="file"; DUMP="$2"; shift 2 ;;
    --identity) IDENTITY="$2"; shift 2 ;;
    --latest) MODE=latest; shift ;;
    --local) MODE=local; shift ;;
    *) echo "unknown option $1" >&2; exit 2 ;;
  esac
done
[[ -n "$MODE" ]] || { echo "usage: see the header of this script" >&2; exit 2; }

# shellcheck source=nela-metrics.sh
source "$(dirname "$0")/nela-metrics.sh"

start=$(date +%s)
work=$(mktemp -d)
container="nela-restore-drill-$$"
# Metrics are written on every exit, also when fetching or decrypting the dump stops the script early;
# otherwise the alert would still see last month's success.
finish() {
  local code=$?
  docker rm -f "$container" >/dev/null 2>&1 || true
  rm -rf "$work"
  write_nela_metrics "$TEXTFILE_DIR" restore "$code" "$start" nela_restore_drill 2>/dev/null || true
  if [[ $code -ne 0 ]]; then
    echo "RESTORE DRILL FAILED (exit $code)" >&2
  else
    echo "RESTORE DRILL PASSED in $(($(date +%s) - start)) s"
  fi
}
trap finish EXIT

case "$MODE" in
  local)
    local_pg="${NELA_LOCAL_PG_CONTAINER:-nela-postgres-1}"
    docker exec "$local_pg" pg_dump -U postgres --format=custom --dbname=nela > "$work/nela.dump"
    source_version=$(docker exec "$local_pg" psql -U postgres -d nela -Atc \
      "SELECT max(version::int) FROM nela.flyway_schema_history WHERE success")
    ;;
  latest)
    : "${NELA_BACKUP_REMOTE:?}"
    newest=$(rclone lsf "$NELA_BACKUP_REMOTE/daily" | sort | tail -n 1)
    rclone copyto "$NELA_BACKUP_REMOTE/daily/$newest" "$work/nela.dump.age"
    age --decrypt --identity "${IDENTITY:?age identity file}" "$work/nela.dump.age" > "$work/nela.dump"
    source_version=""
    ;;
  file)
    age --decrypt --identity "${IDENTITY:?age identity file}" "$DUMP" > "$work/nela.dump"
    source_version=""
    ;;
esac

status=0
fail() { echo "$*" >&2; status=1; }
q() { docker exec "$container" psql -U postgres -d nela -Atc "$1"; }
exact_counts() {
  "$@" psql -U postgres -d nela -Atc "SELECT relname || ' ' || (xpath('/row/c/text()', query_to_xml('SELECT count(*) AS c FROM nela.' || quote_ident(relname), false, true, '')))[1]::text
    FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE n.nspname = 'nela' AND c.relkind = 'r' ORDER BY relname"
}

# Each step is checked explicitly: in a drill, a silent failure would be worse than none.
docker run -d --name "$container" -e POSTGRES_PASSWORD=drill -e POSTGRES_DB=nela "$IMAGE" >/dev/null || fail "drill container did not start"
# The image runs a temporary server for initialisation first; wait for the real one.
for _ in $(seq 1 90); do
  [[ $status -eq 0 ]] || break
  docker logs "$container" 2>&1 | grep -q "PostgreSQL init process complete" &&
    docker exec "$container" pg_isready -U postgres -d nela >/dev/null 2>&1 && break
  sleep 1
done
if [[ $status -eq 0 ]]; then
  docker exec "$container" psql -U postgres -d nela -qc "CREATE ROLE nela_owner; CREATE ROLE nela_app;" || fail "roles not created"
  docker exec -i "$container" pg_restore -U postgres -d nela --exit-on-error < "$work/nela.dump" || fail "pg_restore failed"
fi
if [[ $status -eq 0 ]]; then
  restored_version=$(q "SELECT max(version::int) FROM nela.flyway_schema_history WHERE success") || fail "no Flyway history"
  echo "Flyway version restored: ${restored_version:-none}${source_version:+ (source $source_version)}"
  [[ -n "$restored_version" ]] || fail "no schema version after restore"
  [[ -z "$source_version" || "$restored_version" == "$source_version" ]] || fail "schema version differs from the source"

  missing_rls=$(q "SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                   JOIN information_schema.columns k ON k.table_schema = n.nspname AND k.table_name = c.relname AND k.column_name = 'account_id'
                   WHERE n.nspname = 'nela' AND c.relkind = 'r' AND c.relname <> 'job' AND NOT c.relrowsecurity")
  [[ -z "$missing_rls" ]] || fail "tables without RLS after restore: $missing_rls"

  if [[ "$MODE" == local ]]; then
    restored_counts=$(exact_counts docker exec "$container")
    source_exact=$(exact_counts docker exec "${NELA_LOCAL_PG_CONTAINER:-nela-postgres-1}")
    [[ -n "$restored_counts" ]] || fail "no tables after restore"
    # Rows written while the dump ran may differ only in technical tables.
    changed=$(diff <(echo "$source_exact") <(echo "$restored_counts") | grep -E '^[<>]' | awk '{print $2}' | sort -u |
              grep -vE '^(job|spring_session|spring_session_attributes|system_heartbeat|idempotency_key|audit_log)$' || true)
    [[ -z "$changed" ]] || fail "row counts differ in: $changed"
    echo "Tables and rows after restore:"; echo "$restored_counts"
  elif [[ -f "$EXPECT" ]]; then
    while read -r table min; do
      [[ -z "$table" || "$table" == \#* ]] && continue
      n=$(q "SELECT count(*) FROM nela.$table")
      [[ "${n:-0}" -ge "$min" ]] || fail "$table has ${n:-0} rows, expected at least $min"
    done < "$EXPECT"
  fi
fi

exit "$status"
