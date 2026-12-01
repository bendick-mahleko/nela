#!/usr/bin/env bash
# Shared helper: writes backup metrics for node_exporter's textfile collector (as ERIKA's metrics.sh).
#   nela_backup_last_run_timestamp_seconds{kind}
#   nela_backup_last_success_timestamp_seconds{kind}
#   nela_backup_last_status{kind}          1 = ok, 0 = failed
#   nela_backup_duration_seconds{kind}
write_nela_metrics() {
  local dir="$1" kind="$2" status="$3" start="$4" prefix="${5:-nela_backup}"
  local now file tmp ok last_success
  now=$(date +%s)
  file="$dir/${prefix}_${kind}.prom"
  tmp="$file.$$"
  ok=$([[ "$status" -eq 0 ]] && echo 1 || echo 0)
  last_success=$(grep -oP "^${prefix}_last_success_timestamp_seconds\{kind=\"$kind\"\} \K[0-9]+" "$file" 2>/dev/null || echo 0)
  [[ "$ok" -eq 1 ]] && last_success=$now
  mkdir -p "$dir"
  {
    echo "${prefix}_last_run_timestamp_seconds{kind=\"$kind\"} $now"
    echo "${prefix}_last_success_timestamp_seconds{kind=\"$kind\"} $last_success"
    echo "${prefix}_last_status{kind=\"$kind\"} $ok"
    echo "${prefix}_duration_seconds{kind=\"$kind\"} $((now - start))"
  } > "$tmp"
  mv "$tmp" "$file"
}
