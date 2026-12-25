#!/usr/bin/env bash
# Nightly copy of the nela bucket (receipts, statement PDFs, exports) to a bucket in the second data
# centre (ADR 0013). Objects are write-once by content hash; deletions are propagated, so a deleted
# account (AC-03) is also gone from the replica after the next run.
#
#   nela-replicate-bucket.sh    (systemd: nela-bucket-replicate.timer, 03:15)
set -euo pipefail

: "${NELA_BUCKET_SOURCE:?rclone remote of the nela bucket, e.g. fsn1:nela}"
: "${NELA_BUCKET_REPLICA:?rclone remote of the replica, e.g. hel1:nela-replica}"
TEXTFILE_DIR="${NELA_TEXTFILE_DIR:-/var/lib/node_exporter/textfile}"

# shellcheck source=nela-metrics.sh
source "$(dirname "$0")/nela-metrics.sh"

start=$(date +%s)
status=0
# The quarantine prefix (unscanned uploads) is never copied.
rclone sync "$NELA_BUCKET_SOURCE" "$NELA_BUCKET_REPLICA" --exclude "upload/**" --checksum --fast-list || status=$?
write_nela_metrics "$TEXTFILE_DIR" bucket_replica "$status" "$start"
exit "$status"
