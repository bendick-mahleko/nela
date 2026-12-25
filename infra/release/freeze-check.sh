#!/usr/bin/env bash
# Deploy freeze for the season (build plan Stage 12, ADR 0015): from 1 January to 31 March only fix
# releases go to production – a patch increase of the release running now (v1.4.2 → v1.4.3). Anything
# else needs an annotated tag whose message contains a line "Freeze-Exception: <reason>" (for example
# the launch release on 2 January). Called by the production deploy job.
#
#   freeze-check.sh <new-tag> <previous-tag> [YYYY-MM-DD] [tag-message-file]
#
# Exit 0: deploy allowed. Exit 1: blocked (the reason is printed).
set -euo pipefail

NEW="${1:?usage: freeze-check.sh NEW-TAG PREVIOUS-TAG [DATE] [TAG-MESSAGE-FILE]}"
PREVIOUS="${2:-}"
TODAY="${3:-$(TZ=Europe/Berlin date +%F)}"
MESSAGE_FILE="${4:-}"

month_day="${TODAY:5:5}"
if [[ "$month_day" > "03-31" ]]; then
  echo "No freeze on $TODAY: $NEW may be deployed."
  exit 0
fi

if [[ -n "$MESSAGE_FILE" && -f "$MESSAGE_FILE" ]] && grep -qE '^Freeze-Exception: .+' "$MESSAGE_FILE"; then
  echo "Freeze on $TODAY, but $NEW carries an exception: $(grep -E '^Freeze-Exception: ' "$MESSAGE_FILE" | head -n 1)"
  exit 0
fi

semver='^v([0-9]+)\.([0-9]+)\.([0-9]+)$'
if [[ ! "$NEW" =~ $semver ]]; then
  echo "Freeze on $TODAY: $NEW is not a release tag vX.Y.Z – blocked." >&2
  exit 1
fi
new_major="${BASH_REMATCH[1]}" new_minor="${BASH_REMATCH[2]}" new_patch="${BASH_REMATCH[3]}"
if [[ ! "$PREVIOUS" =~ $semver ]]; then
  echo "Freeze on $TODAY: no previous release to compare with – blocked (use a Freeze-Exception)." >&2
  exit 1
fi
prev_major="${BASH_REMATCH[1]}" prev_minor="${BASH_REMATCH[2]}" prev_patch="${BASH_REMATCH[3]}"

if [[ "$new_major" == "$prev_major" && "$new_minor" == "$prev_minor" && "$new_patch" -gt "$prev_patch" ]]; then
  echo "Freeze on $TODAY: $NEW is a fix release of $PREVIOUS – allowed."
  exit 0
fi
echo "Freeze on $TODAY (1 Jan – 31 Mar): $NEW is not a fix release of $PREVIOUS – blocked. Only patch releases, or an annotated tag with 'Freeze-Exception: <reason>'." >&2
exit 1
