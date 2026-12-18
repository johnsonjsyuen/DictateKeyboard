#!/usr/bin/env bash
set -euo pipefail

# Gradle can exit successfully after an uncaught exception on a worker or
# AWT thread. GitHub's error annotations alone don't fail the step.
log=$(mktemp)
trap 'rm -f "$log"' EXIT
./gradlew --console=plain "$@" 2>&1 | tee "$log"

if grep -Eq '^[[:space:]]*Exception in thread "' "$log"; then
  echo '::error::Uncaught JVM exception in Gradle output. See the stack trace above.'
  exit 1
fi
