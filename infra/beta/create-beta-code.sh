#!/usr/bin/env bash
# Creates a beta code for a free licence (Stage 11, docs/beta/README.md). Run on the database server:
#
#   create-beta-code.sh "Haus & Grund Leipzig" 2028-03-31 [max-uses]
#
# Prints the code once; only its SHA-256 is stored. Landlords redeem it under "Abschließen und
# versenden" → "Lizenz" → "Beta-Code einlösen".
set -euo pipefail

LABEL="${1:?usage: create-beta-code.sh LABEL LICENCE-UNTIL [MAX-USES]}"
UNTIL="${2:?usage: create-beta-code.sh LABEL LICENCE-UNTIL [MAX-USES]}"
USES="${3:-1}"
COMPOSE_DIR="${ERIKA_COMPOSE_DIR:-/opt/erika}"

[[ "$UNTIL" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}$ ]] || { echo "LICENCE-UNTIL must be YYYY-MM-DD" >&2; exit 2; }
[[ "$USES" =~ ^[0-9]+$ ]] || { echo "MAX-USES must be a number" >&2; exit 2; }

# 12 characters from an alphabet without 0/O and 1/I, shown as NELA-XXXX-XXXX-XXXX.
raw=$(LC_ALL=C tr -dc 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789' < /dev/urandom | head -c 12)
code="NELA-${raw:0:4}-${raw:4:4}-${raw:8:4}"
normal=$(printf '%s' "$code" | tr -cd 'A-Z0-9')
hash=$(printf '%s' "$normal" | sha256sum | cut -d' ' -f1)

docker compose --project-directory "$COMPOSE_DIR" exec -T -u postgres postgres psql -d nela -v ON_ERROR_STOP=1 \
  -v hash="$hash" -v label="$LABEL" -v until="$UNTIL" -v uses="$USES" <<'SQL'
INSERT INTO nela.beta_code (code_hash, label, licence_until, max_uses)
VALUES (decode(:'hash', 'hex'), :'label', :'until'::date, :'uses'::int);
SQL

echo "Beta code (shown once): $code  – licence until $UNTIL, $USES use(s), label \"$LABEL\""
