#!/usr/bin/env bash
# Publishes what the unskip-verify agent produced for one environment cell, in
# the job without an agent (c8-orchestration-cluster-unskip-verify-cell.yml):
# checks its patch, commits it onto the unskip PR branch when the workflow's own
# test run shows it helps, reopens the closed bugs of tests that still fail,
# and writes the cell result the caller's finalize job reports.
#
# Usage: unskip-publish.sh <agent-output dir> <cell-result.json>
#   The agent-output dir holds what the agent job wrote: status.json,
#   cell-plan.json, baseline-results.json, after-results.json (when the agent
#   changed something), change.patch and unskip-meta.json. It may be missing
#   when the agent job failed.
# Env: GH_TOKEN, GIT_PUSH_HEADER (an http.extraHeader authorizing the push),
#      REPO, BRANCH, PR_NUMBER, VERSION, CELL, CATEGORY, DATABASE, TASKLIST_MODE,
#      RUN_URL, AGENT_RESULT (the agent job's result).
#
# Only the workflow's own measurements decide: whether the tests ran, how many
# failed before and after the change, and which still fail. The agent's
# manifest supplies notes, shown defanged and shortened, and which red tests it
# judged to be product bugs.
set -euo pipefail

in="$1"
result="$2"
scripts="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
mkdir -p "$(dirname "$result")"

read_json() {
  if [ -f "$1" ] && jq -e 'type == "object"' "$1" >/dev/null 2>&1; then
    cat "$1"
  else
    echo '{}'
  fi
}
status=$(read_json "$in/status.json")
plan=$(read_json "$in/cell-plan.json")
meta=$(read_json "$in/unskip-meta.json")
patch="$in/change.patch"

run=$(jq -r '.run // false' <<< "$status")
baseline=$(jq -r '.baseline // ""' <<< "$status")
after=$(jq -r '.after // ""' <<< "$status")
baseline_failed=$(jq -r '.baseline_failed // 0' <<< "$status")
after_failed=$(jq -r '.after_failed // 0' <<< "$status")
agent_step=$(jq -r '.agent_step // "skipped"' <<< "$status")
start_sha=$(jq -r '.start_sha // ""' <<< "$status")
# No status means the agent job died before it could say whether the cell
# applies: report the cell as blocked rather than as not applicable.
unknown=false
if [ "$(jq -r 'has("run")' <<< "$status")" != "true" ]; then
  unknown=true
  agent_step="${AGENT_RESULT:-failure}"
fi

pushed=false
push_blocked=false
reason=""

# A run counts only when Playwright wrote a complete report: it parses, has no
# collection or global errors, and ran at least one test. Anything else is no
# measurement, never zero failures.
report_ok() {
  [ -f "$1" ] && jq -e '(.suites | type == "array") and ((.errors // []) | length == 0)
    and (((.stats.expected // 0) + (.stats.unexpected // 0) + (.stats.flaky // 0)) > 0)' \
    "$1" >/dev/null 2>&1
}

# Outcome of each test the PR un-skipped in one report. A scope test name can be
# a describe title, so it matches a spec's own title or any of its suites'.
# An incomplete report measures nothing, so its red tests reopen no bug.
measure() {
  if ! report_ok "$1"; then
    echo '[]'
    return
  fi
  jq -c --argjson plan "$plan" '
    # spec.ok is also true for a skipped test and for a failure under
    # test.fail(), so each run is judged on its own status.
    def walk(titles): (.specs[]? | {file, titles: (titles + [.title]),
                                    runs: [.tests[]? | select(.status != "skipped")]}),
                      (.suites[]? as $c | $c | walk(titles + [$c.title]));
    [.suites[]? as $s | $s | walk([$s.title])] as $specs
    | [($plan.unskipped_tests // [])[] as $t
       | [$specs[] | select((.file | tostring) as $f
                            | (($t.file | endswith($f)) or ($f | endswith($t.file))))
                   | select(.titles | index($t.test_name))
                   | .runs[]] as $runs
       | {file: $t.file, test_name: $t.test_name, bug: $t.bug,
          state: (if ($runs | length) == 0 then "not-run"
                  elif all($runs[]; (.status == "expected" or .status == "flaky")
                                    and (.expectedStatus // "passed") == "passed")
                  then "green" else "red" end)}]
  ' "$1"
}

# Every test that ran in a report, as file, title path and project.
inventory() {
  [ -f "$1" ] || { echo '[]'; return; }
  jq -c '
    def walk(titles): (.specs[]? as $sp | $sp.tests[]? | select(.status != "skipped")
                       | "\($sp.file) › \((titles + [$sp.title]) | join(" › ")) [\(.projectName // "")]"),
                      (.suites[]? as $c | $c | walk(titles + [$c.title]));
    [.suites[]? as $s | $s | walk([])] | unique' "$1" 2>/dev/null || echo '[]'
}
baseline_results="$in/baseline-results.json"
after_results="$in/after-results.json"
baseline_measured=$(measure "$baseline_results")
after_measured=$(measure "$after_results")
# The change may not make a test disappear: every test the baseline ran, in
# every project, must run again on the change. Comparing whole inventories also
# catches a deleted child of an un-skipped describe block.
vanished=$(jq -rn --argjson b "$(inventory "$baseline_results")" --argjson a "$(inventory "$after_results")" '
  ($b - $a) | .[0:10] | join("; ")')
# Playwright's exit status says green; the per-test results must agree, since
# a test under test.fail() or skipped exits 0 without passing.
# A test that did not run (filtered out, or skipped at run time) has not
# passed either: every un-skipped test of the cell must be green.
not_green_in() { jq '[.[] | select(.state != "green")] | length' <<< "$1"; }
not_run_in() { jq -r '[.[] | select(.state == "not-run") | "\(.file) › \(.test_name)"] | join("; ")' <<< "$1"; }
if [ "$after" = "green" ] && [ "$(not_green_in "$after_measured")" -gt 0 ]; then after=red; fi
if [ "$baseline" = "green" ] && [ "$(not_green_in "$baseline_measured")" -gt 0 ]; then baseline=red; fi
# Failed runs, counting a run under test.fail() as failed.
failed_count() {
  jq '[.. | objects | select(has("expectedStatus") and has("status")) | select(.status != "skipped")
       | select(.status == "unexpected" or .expectedStatus != "passed")] | length' "$1"
}
if report_ok "$baseline_results"; then
  baseline_failed=$(failed_count "$baseline_results")
fi
if report_ok "$after_results"; then
  after_failed=$(failed_count "$after_results")
fi

# The commits the cell measured on, newest first: the publish job's earlier
# repairs among them carry the markers they resolved.
history_file=$(mktemp)
echo '[]' > "$history_file"
# Why earlier repairs could not all be looked for: unavailable (the fetch
# failed) or truncated (a full page and a marker still unresolved).
history_error=""
if [ "$run" = "true" ] && [ -n "$start_sha" ] \
   && [ "$(jq '.manual_markers // [] | length' <<< "$plan")" -gt 0 ]; then
  if ! gh api "repos/${REPO}/commits?sha=${start_sha}&per_page=100" > "$history_file"; then
    echo "::warning::could not list the commits of ${start_sha}; earlier marker repairs cannot be confirmed in this cell"
    echo '[]' > "$history_file"
    history_error=unavailable
  fi
fi
# Per marker file, the commits that changed it, newest first: a repair counts
# only while no later commit but the publish job's changed its file. Marker
# paths are relative to the suite (unskip-scope.py).
file_history=$(mktemp)
echo '{}' > "$file_history"
if [ -z "$history_error" ] && [ "$(jq 'if type == "array" then length else 0 end' "$history_file" 2>/dev/null || echo 0)" -gt 0 ]; then
  while IFS= read -r marker_path; do
    uri=$(jq -rn --arg p "qa/c8-orchestration-cluster-e2e-test-suite/${marker_path}" '$p | @uri')
    if ! shas=$(gh api "repos/${REPO}/commits?sha=${start_sha}&per_page=100&path=${uri}" --jq '[.[].sha]') \
       || ! jq -e 'type == "array"' <<< "$shas" >/dev/null 2>&1; then
      echo "::warning::could not list the commits that changed ${marker_path}; its earlier marker repairs cannot be confirmed in this cell"
      history_error=unavailable
      continue
    fi
    jq --arg p "$marker_path" --argjson s "$shas" '. + {($p): $s}' "$file_history" > "$file_history.new" \
      && mv "$file_history.new" "$file_history"
  done < <(jq -r '[.manual_markers[]?.path | select(type == "string" and . != "")] | unique[]' <<< "$plan")
fi

publish_patch() {
  # Called in an if, where set -e does not apply: every step checks itself.
  local work msg tip
  work=$(mktemp -d) || return 1
  if ! git clone --quiet --no-tags --depth 1 --single-branch --branch "$BRANCH" \
      "https://github.com/${REPO}.git" "$work/repo"; then
    echo "could not clone ${BRANCH}" > "$reason_file"
    return 1
  fi
  cd "$work/repo" || return 1
  git config core.hooksPath /dev/null \
    && git config user.name "qa-processes[bot]" \
    && git config user.email "qa-processes[bot]@users.noreply.github.com" || return 1

  msg="$work/message"
  {
    echo "test: repair stale un-skipped tests (unskip ${VERSION}, ${CELL})"
    echo ""
    jq -r 'def clean: tostring | gsub("[[:cntrl:]]"; " ") | gsub("@"; "@\u200b")
             | gsub("#(?<d>[0-9])"; "#\u200b\(.d)")
             | gsub("\\b(?<k>close|fix|resolve)(?<s>[sd]?|e[sd])(?<c>:?\\s+https?:)"; "\(.k)\u200b\(.s)\(.c)"; "i")
             | .[0:400];
           [.root_cause, .fix] | map(select(. != null and . != "") | clean) | .[]' <<< "$meta" \
      | fold -s -w 72
    echo ""
    echo "The scoped specs of the ${CELL} cell failed ${baseline_failed} time(s)"
    echo "before this change and ${after_failed} after it, in ${RUN_URL}"
    # Last, in a paragraph of their own: the markers this change resolves,
    # which later cells and runs read back (unskip-confirm-markers.py). Test
    # titles are the agent's, so @, # and / are JSON-escaped to keep mentions,
    # issue refs and "Fixes <url>" inert.
    if [ -n "$evidence_lines" ]; then
      echo ""
      printf '%s\n' "$evidence_lines"
    fi
  } > "$msg"

  # Only agent branches: the suite PR check skips those, so the pushed code
  # does not run with secrets before a person has read it.
  case "$BRANCH" in
    auto/unskip-?*) ;;
    *) echo "${BRANCH} is not an auto/unskip-* branch" > "$reason_file"; return 1 ;;
  esac
  # The run measured the change on start_sha. On any other tip the combination
  # is untested, so the change is kept as undelivered rather than pushed.
  tip=$(git rev-parse HEAD)
  if [ -z "$start_sha" ] || [ "$tip" != "$start_sha" ]; then
    echo "${BRANCH} moved from ${start_sha:-an unrecorded commit} to ${tip} since the run; the change was not tested on it" > "$reason_file"
    return 1
  fi
  # The branch rules keep an approval through later pushes, so the change would
  # sit under a person's earlier approval, as in nightly-fix-publish.sh. A
  # dismissed approval reads DISMISSED; reviews that cannot be read count as approved.
  local approvals
  if [ -z "${PR_NUMBER:-}" ] \
     || ! approvals=$(gh api --paginate "repos/${REPO}/pulls/${PR_NUMBER}/reviews?per_page=100" \
          --jq '.[] | select(.state == "APPROVED") | .id' 2>/dev/null) \
     || [ -n "$approvals" ]; then
    echo "#${PR_NUMBER:-?} is already approved, or its reviews could not be read; the change was not pushed under that approval" > "$reason_file"
    return 1
  fi
  if ! git apply --index "$patch"; then
    echo "the change does not apply to the tip of ${BRANCH}" > "$reason_file"
    return 1
  fi
  if ! git commit --quiet -F "$msg"; then
    echo "the change could not be committed on ${BRANCH}" > "$reason_file"
    return 1
  fi
  # A plain push: it is rejected if the branch moved after the check above.
  if ! git -c http.extraHeader="$GIT_PUSH_HEADER" push --quiet origin "HEAD:refs/heads/${BRANCH}"; then
    echo "the push to ${BRANCH} was rejected; the branch moved since the run" > "$reason_file"
    return 1
  fi
  git rev-parse HEAD > "$sha_file"
}

# A change is pushed when the workflow's run shows it makes the scoped specs
# pass, or at least fail fewer times than before; never when it is refused.
if [ "$run" = "true" ] && [ -s "$patch" ]; then
  # The check reads the files the patch edits from the branch it applies to.
  target=$(mktemp -d)
  if ! git clone --quiet --no-tags --depth 1 --single-branch --branch "$BRANCH" \
      "https://github.com/${REPO}.git" "$target/repo" >/dev/null 2>&1; then
    reason="could not clone ${BRANCH} to check the change against"
  fi
  if [ -n "${reason:-}" ]; then
    echo "::warning::the agent's change for ${CELL} is not checked: ${reason}"
    reason="refused: ${reason}"
  elif ! reason=$(OC_SCAN_ROOT="$target/repo" bash "$scripts/nightly-fix-check-patch.sh" "$patch" fix); then
    echo "::warning::the agent's change for ${CELL} is refused: ${reason}"
    reason="refused: ${reason}"
  elif ! report_ok "$after_results"; then
    reason="not pushed: the run on the change wrote no complete report"
  elif [ -n "$vanished" ]; then
    reason="not pushed: tests that ran on the baseline did not run on the change: ${vanished}"
  elif [ "$after" = "green" ] \
       || { [ "$after" = "red" ] && report_ok "$baseline_results" && [ "$after_failed" -lt "$baseline_failed" ]; }; then
    reason_file=$(mktemp)
    sha_file=$(mktemp)
    # A change pushed because it fails less can still restore a marker's test;
    # each test recorded must be green itself, while this cell reads partial.
    evidence_lines=$(python3 -I "$scripts/unskip-confirm-markers.py" "$plan" "$meta" "$patch" \
        "$baseline_results" "$after_results" true green "$history_file" "" "$file_history" \
      | jq -r '.[] | select(.tests) | "Unskip-Marker: " + ({path, line, file: .tests[0].file, tests: [.tests[].titles]}
               | tojson | gsub("@"; "\\u0040") | gsub("#"; "\\u0023") | gsub("/"; "\\u002f"))')
    if (publish_patch); then
      pushed=true
      reason=""
    else
      push_blocked=true
      reason=$(cat "$reason_file")
      reason=${reason:-"the change could not be pushed to ${BRANCH}"}
      cp "$patch" "$(dirname "$result")/undelivered-${CELL}.patch"
    fi
  else
    reason="not pushed: the specs failed ${baseline_failed} time(s) before the change and ${after_failed} after it"
  fi
fi

# The commit the cell's verdict is about: the pushed commit (the tree the run
# on the change measured), else the commit the baseline ran on. Finalize
# trusts a verdict only while this is still the branch tip. publish_patch runs
# in a subshell in its own clone, so it hands the pushed commit back in a file.
measured_sha="$start_sha"
if [ "$pushed" = "true" ]; then
  measured_sha=$(cat "$sha_file" 2>/dev/null || echo "")
fi

not_run=""
if [ "$run" = "true" ] && [ "$unknown" != "true" ]; then
  if [ "$pushed" = "true" ]; then not_run=$(not_run_in "$after_measured"); else not_run=$(not_run_in "$baseline_measured"); fi
fi

if [ "$unknown" = "true" ]; then
  verdict="blocked"
elif [ "$run" != "true" ]; then
  verdict="not-applicable"
elif [ "$pushed" = "true" ] || [ "$push_blocked" = "true" ]; then
  if [ "$after" = "green" ]; then verdict="fixed"; else verdict="partial"; fi
elif [ "$baseline" = "green" ] && report_ok "$baseline_results"; then
  verdict="green"
else
  verdict="blocked"
fi
# A green change that could not be pushed still reads "fixed": finalize reports
# it as undelivered rather than verified.

# The agent's word on a manual marker is not evidence: unskip-confirm-markers
# resolves a marker only when a test newly run on the pushed, green change is
# that marker's own test, not merely some new test in its file, or when an
# earlier repair this job pushed onto the measured commit names that test and
# it ran green here. An unresolved marker keeps the cell from reading green or
# fixed.
markers=$(python3 -I "$scripts/unskip-confirm-markers.py" "$plan" "$meta" "$patch" \
  "$baseline_results" "$after_results" "$pushed" "$after" "$history_file" "$measured_sha" "$file_history")
if [ "$(jq 'if type == "array" then length else 0 end' "$history_file" 2>/dev/null || echo 0)" -ge 100 ] \
   && [ "$(jq '[.[] | select(.resolved | not)] | length' <<< "$markers")" -gt 0 ]; then
  echo "::warning::only the latest 100 commits of ${start_sha} were read; an older marker repair would not be found"
  # A failed lookup says more than a full page does.
  history_error=${history_error:-truncated}
fi
if [ "$(jq '[.[] | select(.resolved | not)] | length' <<< "$markers")" -gt 0 ]; then
  case "$verdict" in
    green|fixed) verdict="partial" ;;
  esac
fi

# The per-test outcomes, and the bugs reopened from them, describe what the
# branch now holds: the change when it was pushed, else the baseline.
measured="$baseline_measured"
[ "$pushed" = "true" ] && measured="$after_measured"

# Reopen the closed bug of a test the agent judged a product bug, only when the
# workflow's run shows it still failing and the bug is a camunda/camunda issue.
reopened='[]'
if [ "$run" = "true" ]; then
  while IFS=$'\t' read -r file name bug; do
    [ -n "$bug" ] || continue
    if ! [[ "$bug" =~ ^https://github\.com/${REPO}/issues/([0-9]+)$ ]]; then
      continue
    fi
    number="${BASH_REMATCH[1]}"
    state=$(gh api "repos/${REPO}/issues/${number}" --jq '.state' 2>/dev/null || echo unknown)
    # An open bug was reopened by an earlier cell or by a human: it is listed,
    # not commented on again.
    if [ "$state" = "closed" ]; then
      gh api --method PATCH "repos/${REPO}/issues/${number}" -f state=open >/dev/null || continue
    elif [ "$state" = "open" ]; then
      reopened=$(jq -c --arg url "$bug" '. + [{issue_url: $url, was: "open"}]' <<< "$reopened")
      continue
    else
      continue
    fi
    body=$(jq -rn --arg file "$file" --arg name "$name" --arg cell "$CELL" \
             --arg pr "$PR_NUMBER" --arg repo "$REPO" --arg run "$RUN_URL" '
      def clean: gsub("[[:cntrl:]`]"; " ") | gsub("@"; "@\u200b") | .[0:200];
      "The test `\($file | clean)` › \($name | clean) still fails against a live `\($cell)` " +
      "environment after its skip was removed in https://github.com/\($repo)/pull/\($pr) " +
      "(verification run: \($run)), so this bug is reopened. The unskip verify agent judged " +
      "the failure a product bug, and the test run of the workflow confirms it.\n\n---\n" +
      "_Generated by the C8 Orchestration Cluster Unskip Verify workflow_"')
    gh api "repos/${REPO}/issues/${number}/comments" -f body="$body" >/dev/null || true
    reopened=$(jq -c --arg url "$bug" --arg was "$state" '. + [{issue_url: $url, was: $was}]' <<< "$reopened")
  done < <(jq -r --argjson meta "$meta" '
      .[] | select(.state == "red") as $t
      | select(any(($meta.tests // [])[]?;
                   type == "object" and .outcome == "product-bug"
                   and .file == $t.file and .test_name == $t.test_name))
      | [$t.file, $t.test_name, ($t.bug // "")] | @tsv' <<< "$measured")
fi

if [ "$(jq 'length' <<< "$reopened")" -gt 0 ] && [ -n "$PR_NUMBER" ]; then
  body=$(jq -rn --argjson reopened "$reopened" --arg cell "$CELL" --arg run "$RUN_URL" '
    "Still failing in the `\($cell)` environment: the agent judged these failures product bugs " +
    "and the test run of the workflow (\($run)) confirms them. The tests stay un-skipped and " +
    "their bugs are open:\n\n" +
    ([$reopened[] | "- \(.issue_url)" + (if .was == "closed" then " (reopened)" else "" end)] | join("\n")) +
    "\n\n---\n_Generated by the C8 Orchestration Cluster Unskip Verify workflow_"')
  gh api "repos/${REPO}/issues/${PR_NUMBER}/comments" -f body="$body" >/dev/null || true
fi

agent_reported=false
jq -e '(.verdict | type) == "string"' <<< "$meta" >/dev/null 2>&1 && agent_reported=true

jq -n \
  --arg cell "$CELL" --arg category "$CATEGORY" --arg database "$DATABASE" \
  --arg tasklist_mode "$TASKLIST_MODE" --arg run_url "$RUN_URL" \
  --arg run "$run" --argjson unknown "$unknown" --arg baseline "$baseline" --arg after "$after" \
  --arg agent_step "$agent_step" --argjson agent_reported "$agent_reported" \
  --arg verdict "$verdict" --argjson pushed "$pushed" --argjson push_blocked "$push_blocked" \
  --arg reason "$reason" --argjson measured "$measured" --argjson reopened "$reopened" \
  --arg measured_sha "$measured_sha" --arg history_error "$history_error" \
  --argjson after_measured "$after_measured" --arg not_run "$not_run" \
  --argjson meta "$meta" --argjson plan "$plan" --argjson markers "$markers" '
  # Mentions, issue refs and "Fixes <url>" are defused as nightly-fix-publish.sh
  # does: this text lands in the PR body, and a merge would act on them.
  def clean: tostring | gsub("[[:cntrl:]]"; " ") | gsub("@"; "@\u200b")
    | gsub("#(?<d>[0-9])"; "#\u200b\(.d)")
    | gsub("\\b(?<k>close|fix|resolve)(?<s>[sd]?|e[sd])(?<c>:?\\s+https?:)"; "\(.k)\u200b\(.s)\(.c)"; "i")
    | .[0:300];
  def note($m; $f; $n): [($m.tests // [])[]? | select(type == "object" and .file == $f and .test_name == $n)
                         | .note // empty | select(. != "") | clean] | first // "";
  {
    cell: $cell, category: $category, database: $database,
    tasklist_mode: $tasklist_mode, run_url: $run_url,
    applicable: ($run == "true" or $unknown),
    measured_sha: (if $measured_sha == "" then null else $measured_sha end),
    baseline: (if $baseline == "" then null else $baseline end),
    after: (if $after == "" then null else $after end),
    agent_step: $agent_step,
    agent_reported: $agent_reported,
    verdict: $verdict,
    pushed: $pushed,
    push_blocked: $push_blocked,
    push_blocked_reason: (if $reason == "" then null else ($reason | clean) end),
    reopened: $reopened,
    tests: [$measured[] | . as $t
            | {file, test_name,
               outcome: (if .state == "green" then (if $pushed then "fixed" else "green" end)
                         elif .state == "not-run" then "not-run"
                         elif ([$reopened[].issue_url] | index($t.bug)) then "product-bug"
                         else "still-red" end),
               note: note($meta; .file; .test_name)}],
    tests_after: [$after_measured[] | {file, test_name, state}],
    not_run: (if $not_run == "" then null else ($not_run | clean) end),
    history_error: (if $history_error == "" then null else $history_error end),
    manual_markers: [$markers[] | {path: (.path | clean), line, resolved,
                                    outcome: (.outcome | clean), note: (.note | clean),
                                    commit: (if (.commit // "" | test("^[0-9a-f]{40}$"))
                                             then .commit else null end),
                                    tests: [(.tests // [])[] | {file: (.file | clean),
                                            titles: [.titles[] | clean]}]}],
    meta: {root_cause: ($meta.root_cause // "" | clean), note: ($meta.note // "" | clean)},
    plan: {spec_paths: ($plan.spec_paths // []),
           unskipped_tests: ($plan.unskipped_tests // []),
           manual_markers: ($plan.manual_markers // []),
           unsupported: ($plan.unsupported // [])}
  }' > "$result"
cat "$result"
