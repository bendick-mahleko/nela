#!/usr/bin/env bash
# Tests for freeze-check.sh (CI job "Infrastructure").
set -uo pipefail
cd "$(dirname "$0")" || exit 1

failures=0
expect() {
  local want="$1"; shift
  if ./freeze-check.sh "$@" >/dev/null 2>&1; then got=allowed; else got=blocked; fi
  if [[ "$got" != "$want" ]]; then
    echo "FAIL: freeze-check.sh $* → $got (expected $want)"
    failures=$((failures + 1))
  fi
}

exception=$(mktemp)
printf 'NELA 1.0.0\n\nFreeze-Exception: launch on 2 January\n' > "$exception"
plain=$(mktemp)
printf 'NELA 1.1.0\n' > "$plain"
trap 'rm -f "$exception" "$plain"' EXIT

expect allowed v1.1.0 v1.0.4 2028-04-01                 # after the freeze, anything goes
expect allowed v2.0.0 v1.0.4 2028-12-15
expect allowed v1.0.5 v1.0.4 2028-02-10                 # fix release in the freeze
expect allowed v1.0.7 v1.0.4 2028-03-31                 # last day of the freeze, still a fix
expect blocked v1.1.0 v1.0.4 2028-02-10                 # new minor in the freeze
expect blocked v1.0.4 v1.0.4 2028-01-15                 # same version again
expect blocked v1.0.3 v1.0.4 2028-01-15                 # going back
expect blocked v1.0.5-rc1 v1.0.4 2028-01-15             # not a release tag
expect blocked v1.0.0 "" 2028-01-02                     # launch without exception
expect allowed v1.0.0 "" 2028-01-02 "$exception"        # launch with exception
expect blocked v1.1.0 v1.0.4 2028-02-10 "$plain"        # a message without the exception line

if [[ $failures -gt 0 ]]; then
  echo "$failures freeze-check case(s) failed"
  exit 1
fi
echo "freeze-check: all cases passed"
