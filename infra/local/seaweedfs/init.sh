#!/bin/sh
# Creates NELA's bucket as on the shared object storage. Runs with the storage admin key; the
# app's own key can't create or delete buckets and can only reach the nela bucket.
#   $BUCKET  receipts and PDFs under acc/<account>/<sha256> (Software Design §5), versioned
set -eu
if aws --endpoint-url "$S3_ENDPOINT" s3api head-bucket --bucket "$BUCKET" 2>/dev/null; then
  echo "Bucket $BUCKET exists"
else
  aws --endpoint-url "$S3_ENDPOINT" s3api create-bucket --bucket "$BUCKET"
  echo "Bucket $BUCKET created"
fi
aws --endpoint-url "$S3_ENDPOINT" s3api put-bucket-versioning --bucket "$BUCKET" \
  --versioning-configuration Status=Enabled \
  || echo "Versioning not supported by this S3 implementation; skipped"
