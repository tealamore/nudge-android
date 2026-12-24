#!/usr/bin/env bash
# Runs a command, and runs it again only if Maven Central answered "too many requests", which it
# often does to GitHub's machines. Any other failure, like a failing test, fails at once.
set -u
log=$(mktemp)
for wait in 60 120 240 0; do
  "$@" 2>&1 | tee "$log"
  result=${PIPESTATUS[0]}
  if [ "$result" -eq 0 ]; then exit 0; fi
  if [ "$wait" -eq 0 ] || ! grep -qE 'status code 429|Too Many Requests|response code: 429' "$log"; then exit "$result"; fi
  echo "Maven Central is limiting requests. Trying again in $wait seconds."
  sleep "$wait"
done
