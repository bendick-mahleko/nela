#!/usr/bin/env bash
# One-time set-up of NELA's bucket at the object-storage provider (docs/ops/staging.md, step 4):
# versioning, CORS for the browser's receipt uploads, and the two expiry rules (unscanned uploads
# after one day, non-current versions after 30 days so a deleted account's files really go, AC-03).
# Idempotent: running it again re-applies the same settings.
#
# Runs in the AWS CLI container, so nothing needs installing. From the repository root:
#   docker run --rm -it -v "$PWD/infra/staging/bucket:/work" -e BUCKET=nela-staging \
#     -e WEB_ORIGIN=https://staging.nela-app.de --entrypoint bash amazon/aws-cli /work/setup-bucket.sh
# (Git Bash: prefix MSYS_NO_PATHCONV=1.) It asks for the bucket's access key; nothing is stored.
set -euo pipefail

BUCKET="${BUCKET:?set BUCKET, e.g. nela-staging}"
WEB_ORIGIN="${WEB_ORIGIN:?set WEB_ORIGIN, e.g. https://staging.nela-app.de}"
S3_ENDPOINT="${S3_ENDPOINT:-https://fsn1.your-objectstorage.com}"
export AWS_DEFAULT_REGION="${S3_REGION:-fsn1}"
HERE="$(cd "$(dirname "$0")" && pwd)"

if [[ -z "${AWS_ACCESS_KEY_ID:-}" ]]; then
  read -rp "Access key: " AWS_ACCESS_KEY_ID
  export AWS_ACCESS_KEY_ID
fi
if [[ -z "${AWS_SECRET_ACCESS_KEY:-}" ]]; then
  read -rsp "Secret key: " AWS_SECRET_ACCESS_KEY
  echo
  export AWS_SECRET_ACCESS_KEY
fi

s3() { aws --endpoint-url "$S3_ENDPOINT" s3api "$@"; }

if s3 head-bucket --bucket "$BUCKET" 2>/dev/null; then
  echo "Bucket $BUCKET exists"
else
  s3 create-bucket --bucket "$BUCKET" >/dev/null
  echo "Bucket $BUCKET created"
fi

s3 put-bucket-versioning --bucket "$BUCKET" --versioning-configuration Status=Enabled
CORS="$(mktemp)"
sed "s#__WEB_ORIGIN__#${WEB_ORIGIN}#" "$HERE/cors.json" > "$CORS"
s3 put-bucket-cors --bucket "$BUCKET" --cors-configuration "file://$CORS"
s3 put-bucket-lifecycle-configuration --bucket "$BUCKET" --lifecycle-configuration "file://$HERE/lifecycle.json"

# Read everything back, so a setting the provider silently ignored shows up here.
echo "Versioning: $(s3 get-bucket-versioning --bucket "$BUCKET" --query Status --output text)"
echo "CORS origins: $(s3 get-bucket-cors --bucket "$BUCKET" --query 'CORSRules[].AllowedOrigins[]' --output text)"
echo "Lifecycle rules: $(s3 get-bucket-lifecycle-configuration --bucket "$BUCKET" --query 'Rules[].ID' --output text)"
