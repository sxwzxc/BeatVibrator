#!/usr/bin/env bash
set -euo pipefail

log=$(mktemp)
trap 'rm -f -- "$log"' EXIT

# Default to Google's Maven Central mirror on CI runners to avoid shared-IP HTTP 429 rate limits,
# while settings.gradle.kts keeps official Maven Central as secondary fallback.
export BEATVIBRATOR_MAVEN_CENTRAL="${BEATVIBRATOR_MAVEN_CENTRAL:-google-mirror}"

retry_pattern='(status code (429|500|502|503|504)|could not resolve plugin artifact|Could not (GET|HEAD)|Read timed out|Connection reset)'

for attempt in 1 2 3; do
  if (( attempt > 1 )); then
    cmd=(bash ./gradlew "$@" --refresh-dependencies --console=plain)
  else
    cmd=(bash ./gradlew "$@" --console=plain)
  fi

  if "${cmd[@]}" 2>&1 | tee "$log"; then
    exit 0
  else
    status=${PIPESTATUS[0]}
  fi
  if (( status == 0 )); then exit 1; fi

  if (( attempt == 3 )) || ! grep -Eqi "$retry_pattern" "$log"; then
    exit "$status"
  fi

  if [[ "$BEATVIBRATOR_MAVEN_CENTRAL" == "google-mirror" ]]; then
    export BEATVIBRATOR_MAVEN_CENTRAL="maven-central"
    next_source="official Maven Central"
  else
    export BEATVIBRATOR_MAVEN_CENTRAL="google-mirror"
    next_source="Google Maven Central mirror"
  fi

  wait_seconds=$((5 * attempt))
  echo "::warning::Transient Maven/plugin resolution failure on attempt ${attempt}. Retrying with ${next_source} (--refresh-dependencies) in ${wait_seconds}s."
  sleep "$wait_seconds"
done
