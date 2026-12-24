#!/usr/bin/env bash
# Live Docker Verify for the OC nightly fix agent, run by the workflow rather
# than by the agent: for every fix change, run its tests on the unmodified base
# (the reproduce gate), apply the change, and run them again.
#
# Usage: nightly-fix-verify.sh <repo-root> <agent-output-dir> <test_specs.json> <out.json>
#
# <repo-root> is a clean checkout of the commit the agent branched from, with
# main's start/stop-verify-env.sh already copied into the suite's scripts/, and
# its suite set up as the sandbox's (oc-agent-sandbox-setup.sh): the tests run
# as the sandbox user through oc-agent-playwright, never as this user, which
# holds sudo and the job's runtime token. The environment still starts as this
# user. LOCAL_TEST, CAMUNDA_AUTH_STRATEGY, CAMUNDA_BASIC_AUTH_USERNAME,
# CAMUNDA_BASIC_AUTH_PASSWORD, INCLUDE_SLACK_REPORTER and VERSION are passed on
# to the tests when set.
# Writes {"<change id>": {"verify": ..., "detail": ...}} to <out.json>:
#   verified        -- reproduced on the base, green with the change
#   unverified      -- reproduced on the base, still red (or flaky) with the change
#   not-reproduced  -- green on the base: the change is not published
#   skipped         -- nothing could be measured (no matching test, a test that
#                      did not run on the base, environment down)
# A single attempt each: there is no agent here to refine the change.
# Exits 3 when a container of the environment reaches the internet; the
# workflow then publishes nothing at all.
set -uo pipefail

repo="$1"
out_dir="$2"
specs="$3"
out="$4"
suite="${repo}/qa/c8-orchestration-cluster-e2e-test-suite"
checker="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/nightly-fix-check-patch.sh"
export OC_SCAN_ROOT="$repo"
meta="${out_dir}/fix-meta.json"

if ! [ "$(cat /etc/oc-agent/suite 2>/dev/null)" -ef "$suite" ]; then
  echo "::error::the sandbox is not set up for ${suite}"
  exit 1
fi
# This user's own file: the tests write theirs in the sandbox user's run copy.
report=$(mktemp)
# The tests run code the agent wrote, and this job's log is public: their
# output goes to a file only this user can read, never uploaded.
run_log=$(mktemp)
trap 'rm -f "$report" "$run_log"' EXIT

echo '{}' > "$out"
record() {
  jq --arg id "$1" --arg v "$2" --arg d "$3" '.[$id] = {verify: $v, detail: $d}' "$out" > "$out.tmp" \
    && mv "$out.tmp" "$out"
}

# Every test the change names, joined to its dispatched entry, which says where
# it failed: an e2e test in its Tasklist mode against Elasticsearch, an API test
# against Elasticsearch or, for any RDBMS database, against H2 as the on-demand
# workflow does. Triage names main's mode "current", which is v2. A test that
# was not dispatched cannot be placed, and is dropped.
plan=$(jq -c --slurpfile specs "$specs" '
  [(.changes // [])[] | select(type == "object" and .kind == "fix") | . as $c
   | ($c.tests // [])[] | select(type == "object") | . as $t
   | ($specs[0][] | select(.file == $t.file and .test_name == $t.test_name)) as $s
   | {id: $c.id, file: $s.file, test_name: $s.test_name, type: $s.test_type,
      env: (if $s.test_type == "api" and ($s.database // "") != "" and $s.database != "elasticsearch"
            then "h2" else "es" end),
      mode: (if $s.test_type == "e2e" and $s.tasklist_mode == "v1" then "v1" else "v2" end)}]
  | unique' "$meta")

mapfile -t fix_ids < <(jq -r '(.changes // [])[] | select(type == "object" and .kind == "fix") | .id // empty' "$meta")
declare -A checked=()
for id in "${fix_ids[@]}"; do
  patch="${out_dir}/changes/${id}.patch"
  if [ ! -f "$patch" ]; then
    record "$id" skipped "no patch was exported for this change"
    continue
  fi
  if ! reason=$("$checker" "$patch" fix); then
    record "$id" rejected "$reason"
    continue
  fi
  if [ "$(jq --arg id "$id" '[.[] | select(.id == $id)] | length' <<< "$plan")" -eq 0 ]; then
    record "$id" rejected "the change names no dispatched test to run"
    continue
  fi
  checked[$id]=1
done

reset_base() {
  git -C "$repo" checkout -q -- . && git -C "$repo" clean -fdq -- "$suite"
}

# Status of each named test in the last report: passed, failed, flaky or missing.
# Each test may run in several projects; one failure is enough. A skipped run
# is no measurement, and "expected" counts as passed only when the expected
# status is "passed": under test.fail() a still-failing test is "expected" too.
statuses() {
  local tests_json="$1"
  jq -c --argjson tests "$tests_json" '
    def specs: (.specs[]?), (.suites[]? | specs);
    # A global error (setup, teardown, a collection error) fails the run
    # whatever the named tests did, so the report measures nothing.
    (if ((.errors // []) | length) > 0 then [] else [.suites[]? | specs] end) as $all
    | [$tests[] | . as $t
       | [$all[] | select(.title == $t.test_name and .file == $t.file) | .tests[]?
          | select(.status != "skipped")] as $runs
       | {key: "\($t.file)::\($t.test_name)",
          value: (if ($runs | length) == 0 then "missing"
                  elif any($runs[]; .status == "unexpected" or (.expectedStatus // "passed") != "passed")
                    then "failed"
                  elif any($runs[]; .status == "flaky") then "flaky"
                  elif all($runs[]; .status == "expected") then "passed"
                  else "missing" end)}]
    | from_entries' "$report" 2>/dev/null \
    || jq -cn --argjson tests "$tests_json" '[$tests[] | {key: "\(.file)::\(.test_name)", value: "missing"}] | from_entries'
}

# Every failed or flaky run in the last report, named by file, title path and
# project: a flaky run failed before a retry passed, and Playwright exits 0.
# The suite's teardown projects run in full whatever the filter, so a run
# also covers tests the change does not name.
failures() {
  jq -c '
    def walk(titles): (.specs[]? as $sp | $sp.tests[]? | select(.status != "skipped")
                       | select(.status == "unexpected" or .status == "flaky"
                                or (.expectedStatus // "passed") != "passed")
                       | "\($sp.file) › \((titles + [$sp.title]) | join(" › ")) [\(.projectName // "")]"),
                      (.suites[]? as $c | $c | walk(titles + [$c.title]));
    [.suites[]? as $s | $s | walk([])] | unique' "$report" 2>/dev/null || echo '[]'
}

run_family() {
  local tests_json="$1" files=() pattern projects=() v2_stateless=false env_args=() name
  mapfile -t files < <(jq -r '[.[].file] | unique[]' <<< "$tests_json")
  # Titles are matched literally: --grep takes a regular expression.
  pattern=$(jq -r '[.[].test_name | gsub("(?<c>[.*+?^${}()|\\[\\]\\\\/])"; "\\\(.c)")] | join("|")' <<< "$tests_json")
  case "$(jq -r 'first.family' <<< "$tests_json")" in
    stateless) v2_stateless=true; projects=(--project=request-validation-tests) ;;
    api) projects=(--project=api-tests) ;;
    *) projects=(--project=chromium) ;;
  esac
  # A subset project is not on every branch (stable/8.7 has no api-tests-subset), and
  # Playwright aborts on a project its config does not define.
  if grep -qE "name: *['\"]${projects[0]#--project=}-subset['\"]" "$suite/playwright.config.ts"; then
    projects+=("${projects[0]}-subset")
  fi
  for name in LOCAL_TEST CAMUNDA_AUTH_STRATEGY CAMUNDA_BASIC_AUTH_USERNAME CAMUNDA_BASIC_AUTH_PASSWORD \
              INCLUDE_SLACK_REPORTER VERSION; do
    [ -z "${!name+set}" ] || env_args+=(--env "${name}=${!name}")
  done
  local rc=0
  /usr/libexec/oc-agent/oc-agent-playwright "${env_args[@]}" --env "V2_STATELESS_TESTS=${v2_stateless}" \
    --report "$report" -- "${projects[@]}" --grep "$pattern" --forbid-only "${files[@]}" || rc=$?
  return "$rc"
}

# run_tests runs in a subshell, so its caller checks here that no process of
# the sandbox user is left before it trusts anything the run produced.
sandbox_clean() {
  /usr/libexec/oc-agent/oc-agent-kill || { echo "::error::processes of the sandbox user survived a test run"; exit 1; }
}

# Runs each family of the given tests in its own invocation and prints the
# merged statuses of the named tests, plus "__failed__" (every failed run) and
# "__rc__" (the highest Playwright exit status) for the whole invocation.
run_tests() {
  local tests_json merged='{"__failed__": [], "__rc__": 0}' family part rc
  # One invocation selects one set of projects: request validation, API or e2e.
  tests_json=$(jq -c 'map(. + {family: (if (.file | startswith("v2-stateless-tests/")) then "stateless"
                                        elif .type == "api" then "api" else "e2e" end)})' <<< "$1")
  for family in $(jq -r '[.[].family] | unique[]' <<< "$tests_json"); do
    part=$(jq -c --arg f "$family" '[.[] | select(.family == $f)]' <<< "$tests_json")
    rc=0
    run_family "$part" >>"$run_log" 2>&1 || rc=$?
    merged=$(jq -c --argjson a "$merged" --argjson b "$(statuses "$part")" --argjson f "$(failures)" \
      --argjson rc "$rc" -n '$a + $b | .__failed__ = ($a.__failed__ + $f) | .__rc__ = ([$a.__rc__, $rc] | max)')
  done
  echo "$merged"
}

# Elasticsearch groups first: an H2 group builds Camunda from source, the most
# expensive step there is.
mapfile -t groups < <(jq -r '[.[] | "\(.env) \(.mode)"] | unique | sort_by(startswith("h2")) | .[]' <<< "$plan")
declare -A reproduced_any=() reproduced_hard=() failed_after=() reproduced_set=() missing_base=()
for group in "${groups[@]}"; do
  read -r env mode <<< "$group"
  echo "::group::Verify environment ${env} ${mode}"
  reset_base
  if ! (cd "$suite" && ./scripts/start-verify-env.sh "$env" "$mode"); then
    echo "::warning::the ${env} ${mode} environment did not start"
    for id in "${!checked[@]}"; do
      if jq -e --arg id "$id" --arg e "$env" --arg m "$mode" \
           'any(.[]; .id == $id and .env == $e and .mode == $m)' <<< "$plan" >/dev/null; then
        failed_after[$id]="environment ${env} ${mode} did not start"
      fi
    done
    (cd "$suite" && ./scripts/stop-verify-env.sh) || true
    echo "::endgroup::"
    continue
  fi
  if ! bash "$(dirname "$checker")/oc-agent-container-egress-check.sh"; then
    (cd "$suite" && ./scripts/stop-verify-env.sh) || true
    echo "::endgroup::"
    echo "::error::the ${env} ${mode} environment can reach the internet; nothing is verified or published"
    exit 3
  fi
  for id in "${!checked[@]}"; do
    tests=$(jq -c --arg id "$id" --arg e "$env" --arg m "$mode" \
      '[.[] | select(.id == $id and .env == $e and .mode == $m) | {file, test_name, type}]' <<< "$plan")
    [ "$(jq length <<< "$tests")" -gt 0 ] || continue

    reset_base
    base=$(run_tests "$tests")
    sandbox_clean
    echo "${id} on the base (${env} ${mode}): $(jq -c 'del(.__failed__)' <<< "$base")"
    # Only a failure seen on the base reproduces: a test that did not run there
    # proves nothing about the change.
    unmeasured=$(jq -r --argjson s "$base" '[.[] | select($s["\(.file)::\(.test_name)"] == "missing")
      | "\(.file) › \(.test_name)"] | join("; ")' <<< "$tests")
    [ -z "$unmeasured" ] || missing_base[$id]="${missing_base[$id]:+${missing_base[$id]}; }${unmeasured}"
    repro=$(jq -c --argjson s "$base" '[.[] | select($s["\(.file)::\(.test_name)"] | . == "failed" or . == "flaky")]' <<< "$tests")
    if [ "$(jq length <<< "$repro")" -gt 0 ]; then
      reproduced_any[$id]=1
      # A flaky base passed on retry: one green run after the change proves little.
      if jq -e --argjson s "$base" 'any(.[]; $s["\(.file)::\(.test_name)"] == "failed")' <<< "$tests" >/dev/null; then
        reproduced_hard[$id]=1
      fi
      reproduced_set[$id]="${reproduced_set[$id]:-}$(jq -r '.[] | "\(.file) › \(.test_name)"' <<< "$repro")"$'\n'
    fi
    # The change runs in every environment it names, also where the base was
    # green: a shared helper fixed for one can break another.

    if ! git -C "$repo" apply "${out_dir}/changes/${id}.patch"; then
      failed_after[$id]="the change does not apply to the base"
      continue
    fi
    after=$(run_tests "$tests")
    sandbox_clean
    echo "${id} with the change (${env} ${mode}): $(jq -c 'del(.__failed__)' <<< "$after")"
    red=$(jq -r --argjson s "$after" '[.[] | select($s["\(.file)::\(.test_name)"] != "passed")
      | "\(.file) › \(.test_name): \($s["\(.file)::\(.test_name)"])"] | join("; ")' <<< "$tests")
    [ -z "$red" ] || failed_after[$id]="${failed_after[$id]:+${failed_after[$id]}; }${red}"
    # A test the change does not name may fail too, in a teardown project or
    # through a shared helper: any failure the base did not have counts, and so
    # does a failed run with no failed test (a crash or a global error).
    broke=$(jq -rn --argjson a "$after" --argjson b "$base" '
      ($a.__failed__ - $b.__failed__) | .[0:5] | join("; ")')
    if [ -n "$broke" ]; then
      failed_after[$id]="${failed_after[$id]:+${failed_after[$id]}; }new failures with the change: ${broke}"
    elif [ "$(jq -r '.__rc__' <<< "$after")" != 0 ] && [ "$(jq -r '.__failed__ | length' <<< "$after")" -eq 0 ]; then
      failed_after[$id]="${failed_after[$id]:+${failed_after[$id]}; }the run with the change failed without a failed test"
    fi
  done
  reset_base
  (cd "$suite" && ./scripts/stop-verify-env.sh) || true
  echo "::endgroup::"
done

for id in "${!checked[@]}"; do
  if [ -n "${failed_after[$id]:-}" ] && [ -z "${reproduced_any[$id]:-}" ] \
     && [[ "${failed_after[$id]}" == environment* ]]; then
    record "$id" skipped "${failed_after[$id]}"
  elif [ -n "${failed_after[$id]:-}" ] && [ -n "${reproduced_any[$id]:-}" ]; then
    record "$id" unverified "still red with the change: ${failed_after[$id]}"
  elif [ -n "${failed_after[$id]:-}" ] && [ -n "${missing_base[$id]:-}" ]; then
    record "$id" unverified "red with the change, and the base could not show whether it was red before (did not run: ${missing_base[$id]}): ${failed_after[$id]}"
  elif [ -n "${failed_after[$id]:-}" ]; then
    # Nothing failed before the change, so the red run is the change's own.
    record "$id" not-reproduced "every test of the change passed on the unmodified base, and the change turns it red: ${failed_after[$id]}"
  elif [ -n "${missing_base[$id]:-}" ]; then
    # One environment reproducing does not cover a test another one never ran.
    record "$id" skipped "did not run on the unmodified base: ${missing_base[$id]}"
  elif [ -n "${reproduced_any[$id]:-}" ] && [ -z "${reproduced_hard[$id]:-}" ]; then
    record "$id" skipped "only flaky on the unmodified base, so one green run with the change proves little: $(printf '%s' "${reproduced_set[$id]}" | paste -sd ';' -)"
  elif [ -n "${reproduced_any[$id]:-}" ]; then
    record "$id" verified "red on the base, green with the change: $(printf '%s' "${reproduced_set[$id]}" | paste -sd ';' -)"
  else
    record "$id" not-reproduced "every test of the change passed on the unmodified base"
  fi
done

# Verdicts only: a detail can quote titles of failed tests, which code the agent
# wrote can set, so the details stay in the file the caller scans.
jq -r 'to_entries[] | "\(.key): \(.value.verify)"' "$out"
