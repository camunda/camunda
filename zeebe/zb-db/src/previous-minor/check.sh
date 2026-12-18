#!/bin/bash
# Checks that the previous minor's released zeebe-db can read what the current code writes, by
# running ZeebeRocksDbPreviousMinorIT. The test is excluded from the standard builds; CI runs this
# script in the Zeebe Engine Modules IT shard. It can be run from any directory.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../../.." && pwd)"
cd "$ROOT_DIR"

PARENT_POM="$ROOT_DIR/parent/pom.xml"
MODULE_DIR="$ROOT_DIR/zeebe/zb-db"
RESOLVE_POM="$MODULE_DIR/src/previous-minor/resolve-classpath.xml"
READER_SOURCE="$MODULE_DIR/src/test/java/io/camunda/zeebe/db/previousminor/PreviousMinorReader.java"
OUTPUT_DIR="$MODULE_DIR/target/previous-minor"
REPORT_DIR="$MODULE_DIR/target/failsafe-reports"

property() {
  local value
  value="$(sed -n "s|^ *<$1>\(.*\)</$1>.*|\1|p" "$PARENT_POM" | head -n 1)"
  if [[ -z "$value" ]]; then
    echo "ERROR: property $1 not found in $PARENT_POM" >&2
    exit 1
  fi
  echo "$value"
}

PREVIOUS_VERSION="$(property backwards.compat.version)"
DEPENDENCY_PLUGIN_VERSION="$(property plugin.version.dependency)"
DEPENDENCY_PLUGIN="org.apache.maven.plugins:maven-dependency-plugin:$DEPENDENCY_PLUGIN_VERSION"

for input in "$RESOLVE_POM" "$READER_SOURCE"; do
  if [[ ! -f "$input" ]]; then
    echo "ERROR: missing input $input" >&2
    exit 1
  fi
done

echo "Resolving zeebe-db $PREVIOUS_VERSION with its own dependencies"
rm -rf "$OUTPUT_DIR"
mkdir -p "$OUTPUT_DIR"
./mvnw -B -f "$RESOLVE_POM" \
  -Dprevious.minor.version="$PREVIOUS_VERSION" \
  -DincludeScope=runtime \
  -Dmdep.outputFile="$OUTPUT_DIR/classpath.txt" \
  -Dartifact="io.camunda:zeebe-db:$PREVIOUS_VERSION:pom" \
  -DoutputDirectory="$OUTPUT_DIR" \
  "$DEPENDENCY_PLUGIN:build-classpath" "$DEPENDENCY_PLUGIN:copy"

for output in "$OUTPUT_DIR/classpath.txt" "$OUTPUT_DIR/zeebe-db-$PREVIOUS_VERSION.pom"; do
  if [[ ! -s "$output" ]]; then
    echo "ERROR: resolving the previous minor did not write $output" >&2
    exit 1
  fi
done

echo "Running ZeebeRocksDbPreviousMinorIT"
rm -rf "$REPORT_DIR"
./mvnw -B -pl zeebe/zb-db -am -DskipUTs -DskipChecks -Dit.test=ZeebeRocksDbPreviousMinorIT \
  -Dfailsafe.failIfNoSpecifiedTests=false \
  -Dprevious.minor.classpath.file="$OUTPUT_DIR/classpath.txt" \
  -Dprevious.minor.db-pom="$OUTPUT_DIR/zeebe-db-$PREVIOUS_VERSION.pom" \
  -Dprevious.minor.reader-source="$READER_SOURCE" \
  verify

# Failsafe counts skipped tests as completed and a filtered-away class as no failure, so read the
# fresh report of the class and require that tests ran and none of them was skipped or broken.
REPORT_PATTERN="TEST-io.camunda.zeebe.db.previousminor.ZeebeRocksDbPreviousMinorIT*.xml"
shopt -s nullglob
REPORTS=("$REPORT_DIR"/TEST-io.camunda.zeebe.db.previousminor.ZeebeRocksDbPreviousMinorIT*.xml)
shopt -u nullglob
if [[ "${#REPORTS[@]}" -eq 0 ]]; then
  echo "ERROR: no test ran; expected a report $REPORT_DIR/$REPORT_PATTERN" >&2
  exit 1
fi
if [[ "${#REPORTS[@]}" -ne 1 ]]; then
  echo "ERROR: expected exactly one report $REPORT_DIR/$REPORT_PATTERN, but found" \
    "${#REPORTS[@]}" >&2
  exit 1
fi
REPORT="${REPORTS[0]}"
SUITE="$(grep -m 1 '<testsuite ' "$REPORT" || true)"
attribute() {
  echo "$SUITE" | sed -n "s|.* $1=\"\([0-9]*\)\".*|\1|p"
}
TESTS="$(attribute tests)"
SKIPPED="$(attribute skipped)"
FAILURES="$(attribute failures)"
ERRORS="$(attribute errors)"
if [[ -z "$TESTS" || -z "$SKIPPED" || -z "$FAILURES" || -z "$ERRORS" ]]; then
  echo "ERROR: cannot read the test counts from $REPORT" >&2
  exit 1
fi
if [[ "$TESTS" -eq 0 || "$SKIPPED" -ne 0 || "$FAILURES" -ne 0 || "$ERRORS" -ne 0 ]]; then
  echo "ERROR: expected every test of ZeebeRocksDbPreviousMinorIT to run and pass, but got" \
    "tests=$TESTS skipped=$SKIPPED failures=$FAILURES errors=$ERRORS (see $REPORT)" >&2
  exit 1
fi
echo "OK: $TESTS tests of ZeebeRocksDbPreviousMinorIT passed against zeebe-db $PREVIOUS_VERSION"
