#!/usr/bin/env bash
set -euo pipefail

log=$(mktemp)
trap 'rm -f -- "$log"' EXIT

for attempt in 1 2 3; do
  if bash ./gradlew "$@" --console=plain 2>&1 | tee "$log"; then
    exit 0
  else
    status=${PIPESTATUS[0]}
  fi
  if (( status == 0 )); then exit 1; fi

  if (( attempt == 3 )) || ! grep -Eq 'https://(repo\.maven\.apache\.org|maven-central\.storage-download\.googleapis\.com)/maven2/.*status code 429' "$log"; then
    exit "$status"
  fi

  export BEATVIBRATOR_MAVEN_CENTRAL=google-mirror
  wait_seconds=$((5 * attempt))
  echo "::warning::Maven Central returned HTTP 429. Retrying Gradle with the Google mirror in ${wait_seconds}s."
  sleep "$wait_seconds"
done
