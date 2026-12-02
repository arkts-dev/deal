#!/bin/bash
set -e

JACOCO_DIR="${JACOCO_DIR:-/tmp/opencode/jacoco}"
JACOCO_DIR="$(cd "$JACOCO_DIR" && pwd)"
for asset in "$JACOCO_DIR/jacocoagent.jar" "$JACOCO_DIR/jacococli.jar"; do
  if [ ! -f "$asset" ]; then
    echo "ERROR: missing required file: $asset" >&2
    exit 1
  fi
done

JAVA_BIN="$(command -v java)"
# run_tests prepares coverage after compilation and before admitting any suite.
# No transforming agent, PATH override or noisy JAVA_TOOL_OPTIONS is needed.
export DEAL_COVERAGE_JACOCO="$JACOCO_DIR"
./run_tests.sh "$@"

"$JAVA_BIN" -jar "$JACOCO_DIR/jacococli.jar" version
python3 tools/coverage-report.py "$JAVA_BIN" "$JACOCO_DIR/jacococli.jar"
