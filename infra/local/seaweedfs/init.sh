#!/bin/sh
# Creates NELA's bucket as on the shared object storage. Runs with the storage admin key; the
# app's own key can't create or delete buckets and can only reach the nela bucket.
#   $BUCKET  receipts and PDFs under acc/<account>/<sha256> (Software Design §5), versioned;
#            browser uploads wait under upload/<account>/<id> until the virus scan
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

# Receipts are uploaded by the browser with pre-signed PUTs (Stage 5): CORS for the web origin.
cat > /tmp/cors.json <<JSON
{"CORSRules":[{"AllowedOrigins":["${WEB_ORIGIN:-http://localhost:3100}"],"AllowedMethods":["PUT"],"AllowedHeaders":["*"],"MaxAgeSeconds":3600}]}
JSON
aws --endpoint-url "$S3_ENDPOINT" s3api put-bucket-cors --bucket "$BUCKET" --cors-configuration file:///tmp/cors.json \
  || echo "CORS not supported by this S3 implementation; skipped"
# Uploads wait under upload/ until the virus scan; the worker deletes them, this rule catches leftovers.
cat > /tmp/lifecycle.json <<JSON
{"Rules":[{"ID":"expire-unscanned-uploads","Status":"Enabled","Filter":{"Prefix":"upload/"},"Expiration":{"Days":1}}]}
JSON
aws --endpoint-url "$S3_ENDPOINT" s3api put-bucket-lifecycle-configuration --bucket "$BUCKET" \
  --lifecycle-configuration file:///tmp/lifecycle.json \
  || echo "Lifecycle rule not supported by this S3 implementation; skipped (the worker deletes processed uploads)"
