#!/usr/bin/env bats

# Regression suite for the release merge-back scripts. Minimal by design: every test pins a bug
# actually hit while building these scripts, so a regression fails CI instead of needing manual replay.
#   detect-mergeback-conflict.sh    — operational failure must not masquerade as "clean"; extensionless
#                                     paths must survive (old path-shape filter dropped Makefile/mvnw).
#   triage-mergeback.sh             — a malformed contract must fail loud (reviewer reproduced a
#                                     non-array .paths passing as clean); pathless conflict must stay
#                                     actionable; a '|' in a commit subject must not mis-split.
#   resolve-active-release-pairs.sh — a failed remote lookup must fail closed, never collapse to "none".
#
# No network: fixtures are built at runtime under BATS_TEST_TMPDIR. The detector prints JSON to stdout
# and human context to stderr, so `run_json` captures ONLY stdout and `run_stderr` ONLY stderr.

DETECT="${BATS_TEST_DIRNAME}/detect-mergeback-conflict.sh"
TRIAGE="${BATS_TEST_DIRNAME}/triage-mergeback.sh"
RESOLVE="${BATS_TEST_DIRNAME}/resolve-active-release-pairs.sh"
RENDER="${BATS_TEST_DIRNAME}/render-slack-message.sh"

setup() {
  cd "${BATS_TEST_TMPDIR}"
  rm -rf repo && mkdir repo && cd repo
  git init -q -b main
  git config user.email t@t.dev
  git config user.name tester
}

# commit <msg> <file=content>...
commit() {
  local msg="$1"; shift
  local pair
  for pair in "$@"; do printf '%s\n' "${pair#*=}" > "${pair%%=*}"; done
  git add -A && git commit -qm "$msg"
}

# commit_as <author> <msg> <file=content>...  — like commit() but with an explicit author, so the
# triage automation-author noise filter (github-actions bumps) can be exercised deterministically.
commit_as() {
  local author="$1" msg="$2"; shift 2
  local pair
  for pair in "$@"; do printf '%s\n' "${pair#*=}" > "${pair%%=*}"; done
  git add -A && git commit -qm "$msg" --author="$author"
}

run_json()   { run bash -c 'bash "$@" 2>/dev/null' _ "$@"; }
run_stderr() { run bash -c 'bash "$@" 2>&1 >/dev/null' _ "$@"; }
# Source a script (past its exec guard) and run one of its functions; captures stdout only.
run_fn() { run bash -c 'source "$1"; shift; "$@" 2>/dev/null' _ "$@"; }

# make_remote <dir> <branch...> [tag:<name>...] — build a throwaway repo that `resolve` can treat as a
# remote via `git ls-remote`. One empty base commit, then a branch/tag per arg (`tag:X.Y.Z` makes a
# tag, anything else a branch). Used to exercise the ACTIVE-detection body end-to-end without network.
make_remote() {
  local dir="$1"; shift
  git init -q -b main "$dir"
  git -C "$dir" config user.email t@t.dev
  git -C "$dir" config user.name tester
  git -C "$dir" commit -q --allow-empty -m base
  local ref
  for ref in "$@"; do
    case "$ref" in
      tag:*) git -C "$dir" tag "${ref#tag:}" ;;
      *)     git -C "$dir" branch "$ref" ;;
    esac
  done
}

# ── detect ───────────────────────────────────────────────────────────────────

@test "detect: extensionless root file (Makefile) survives in paths" {
  commit base "Makefile=v0"
  git checkout -q -b release && commit rel "Makefile=release"
  git checkout -q main && commit main "Makefile=main"
  run_json "$DETECT" main release
  [ "$status" -eq 2 ]
  [ "$(jq -r '.paths[0]' <<<"$output")" = Makefile ]
}

@test "detect: an unresolvable ref is operational (exit 3), never clean" {
  commit base "a=1"
  run_json "$DETECT" main no-such-branch
  [ "$status" -eq 3 ]
  [ -z "$output" ]
}

# ── triage: contract validation (reviewer reproductions) ─────────────────────

@test "triage: rejects .paths that is not an array" {
  echo '{"status":"clean","paths":"not-an-array"}' > c.json
  run_stderr "$TRIAGE" main HEAD c.json
  [ "$status" -ne 0 ]
  [[ "$output" == *"malformed detector contract"* ]]
}

@test "triage: rejects status=clean contradicted by a non-empty paths list" {
  echo '{"status":"clean","paths":["x"]}' > c.json
  run_stderr "$TRIAGE" main HEAD c.json
  [ "$status" -ne 0 ]
  [[ "$output" == *"malformed detector contract"* ]]
}

# ── triage: classification ───────────────────────────────────────────────────

@test "triage: pathless conflict (status=conflict, empty paths) stays actionable" {
  echo '{"status":"conflict","paths":[]}' > c.json
  run_json "$TRIAGE" main HEAD c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 1 ]
}

@test "triage: a source file missing on target is flagged, pipe in subject intact" {
  commit base "app.js=v0"
  git checkout -q -b release && commit "feat: fix a|b in app.js" "app.js=release"
  git checkout -q main && commit other "app.js=main"
  echo '{"status":"conflict","paths":["app.js"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 1 ]
  [ "$(jq -r '.source_missing[0].commits[0].missing_on' <<<"$output")" = target ]
  [ "$(jq -r '.source_missing[0].commits[0].subject' <<<"$output")" = "feat: fix a|b in app.js" ]
  # No cherry-pick trailer, so no backport note.
  [ "$(jq -r '.source_missing[0].commits[0] | has("backport_of")' <<<"$output")" = false ]
}

@test "triage: an adjusted backport of a commit already on target stays actionable, noted as such" {
  # release-8.11.0-alpha2 shape: the fix landed on main, its backport to the release was adjusted to
  # apply (new patch-id), so git cherry calls it missing on target. The note names the original.
  commit base $'app.js=A\nB\nC'
  git branch release
  commit "fix: harden B" $'app.js=A\nB-main\nC'
  original="$(git rev-parse HEAD)"
  git checkout -q release && commit $'fix: harden B\n\n(cherry picked from commit '"$original"')' $'app.js=A\nB-release\nC'
  echo '{"status":"conflict","paths":["app.js"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 1 ]
  [ "$(jq -r '.source_missing[0].commits[0].backport_of' <<<"$output")" = "$original" ]
  [ "$(jq -r '.source_missing[0].commits[0].backport_status' <<<"$output")" = on_target ]
}

@test "triage: a backport whose original was reverted on target is noted reverted_on_target" {
  commit base $'app.js=A\nB\nC'
  git branch release
  commit "fix: harden B" $'app.js=A\nB-main\nC'
  original="$(git rev-parse HEAD)"
  git revert --no-edit "$original" >/dev/null
  git checkout -q release && commit $'fix: harden B\n\n(cherry picked from commit '"$original"')' $'app.js=A\nB-release\nC'
  echo '{"status":"conflict","paths":["app.js"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 1 ]
  [ "$(jq -r '.source_missing[0].commits[0].backport_status' <<<"$output")" = reverted_on_target ]
}

@test "triage: a revert made before the release branched still marks the original reverted_on_target" {
  # The original and its revert both predate the fork; the release then brings the change back with
  # an adjusted backport. The original is a target ancestor, but target does not have its change.
  commit base $'app.js=A\nB\nC'
  commit "fix: harden B" $'app.js=A\nB-main\nC'
  original="$(git rev-parse HEAD)"
  git revert --no-edit "$original" >/dev/null
  git branch release
  git checkout -q release && commit $'fix: harden B\n\n(cherry picked from commit '"$original"')' $'app.js=A\nB-release\nC'
  echo '{"status":"conflict","paths":["app.js"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.source_missing[0].commits[0].backport_status' <<<"$output")" = reverted_on_target ]
}

@test "triage: a target-only re-fix on a conflicting line (missing on release) is flagged, missing_on=release" {
  # INC-6953 shape, and the reason the FORWARD check alone is blind. base has line Y. release re-applies
  # the SAME edit main already made (Y->Y2) as a patch-identical commit, so git cherry sees it as present
  # and the forward direction finds NOTHING. main then makes a FURTHER edit to that same line (Y2->Y3)
  # that never reached release. The three-way merge conflicts (base Y, release Y2, main Y3 — both sides
  # diverge from base), and only the conflict-tied REVERSE check surfaces the main-only commit. Without
  # it the path lands silently in source_drift with action_count 0.
  commit base $'app.js=X\nY\nZ'
  git branch release
  commit "shared: bump Y on main" $'app.js=X\nY2\nZ'                        # main P
  git checkout -q release && commit "shared: bump Y on release" $'app.js=X\nY2\nZ'   # release P' (patch-identical to P, distinct SHA)
  git checkout -q main && commit "fix: Y2 to Y3 (main only)" $'app.js=X\nY3\nZ'   # main Q, missing on release
  echo '{"status":"conflict","paths":["app.js"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 1 ]
  [ "$(jq -r '.source_missing[0].path' <<<"$output")" = app.js ]
  [ "$(jq -r '.source_missing[0].commits[0].missing_on' <<<"$output")" = release ]
  [ "$(jq -r '.source_missing[0].commits[0].subject' <<<"$output")" = "fix: Y2 to Y3 (main only)" ]
  [ "$(jq -r '.source_drift | length' <<<"$output")" -eq 0 ]
}

@test "triage: reverse attribution is tied to the conflict lines, not the whole file (decoy excluded)" {
  # Flood guard. Same forward-blind conflict as above on line Y, PLUS a decoy: another main-only commit
  # (also missing on release, also touching app.js) on a far, unrelated line. The reverse look blames
  # only the conflicting line's range, so it surfaces the conflict-line commit and NOT the decoy — the
  # whole-file/blanket-target-ahead sweep that caused the flood would have pulled the decoy in too.
  commit base $'app.js=X\nY\nZ\nW\nV'
  git branch release
  commit "shared: bump Y on main" $'app.js=X\nY2\nZ\nW\nV'                        # main P
  git checkout -q release && commit "shared: bump Y on release" $'app.js=X\nY2\nZ\nW\nV'   # release P' (patch-identical)
  git checkout -q main && commit "fix: Y2 to Y3 (main only)" $'app.js=X\nY3\nZ\nW\nV'       # main Q, on the conflict line
  commit "chore: V to V2 (decoy, off the conflict)" $'app.js=X\nY3\nZ\nW\nV2'                # main D, missing on release, far line
  echo '{"status":"conflict","paths":["app.js"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 1 ]
  [ "$(jq -r '.source_missing[0].path' <<<"$output")" = app.js ]
  [ "$(jq -r '.source_missing[0].commits | length' <<<"$output")" -eq 1 ]
  [ "$(jq -r '.source_missing[0].commits[0].subject' <<<"$output")" = "fix: Y2 to Y3 (main only)" ]
  [ "$(jq -r '.source_missing[0].commits[0].missing_on' <<<"$output")" = release ]
}

@test "triage: modify/delete blind spot (target deletes a line release edits) is flagged needs_review" {
  # Fixture: a patch-equivalent shared edit on the clashing line, then a TARGET-only deletion. The
  # reverse blame has no surviving target line to blame, so the path must land in needs_review — a
  # conflict a human resolves, not a source_missing alarm (nothing was forgotten) and not source_drift.
  commit base $'app.js=X\nY\nZ'
  git branch release
  commit "shared: bump Y on main" $'app.js=X\nY2\nZ'        # main P
  commit "chore: drop the line on main" $'app.js=X\nZ'      # main deletion, missing on release
  git checkout -q release && commit "shared: bump Y on release" $'app.js=X\nY2\nZ'  # release P' (patch-identical)
  echo '{"status":"conflict","paths":["app.js"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 1 ]
  [ "$(jq -r '.needs_review[0].path' <<<"$output")" = app.js ]
  [ "$(jq -r '.source_missing | length' <<<"$output")" -eq 0 ]
  [ "$(jq -r '.source_drift | length' <<<"$output")" -eq 0 ]
}

@test "triage: add/add blind spot (same insertion both sides, target then modifies it) is flagged needs_review" {
  # Fixture: both branches independently apply the SAME insertion (patch-identical, so the forward
  # check sees it present), then the target modifies the inserted line. The release-side pure insertion
  # carries no base span to overlap, so it must land in needs_review rather than source_drift.
  commit base $'app.js=X\nZ'
  git branch release
  commit "shared: insert Y on main" $'app.js=X\nY\nZ'       # main P (insertion)
  commit "fix: Y to Y2 on main" $'app.js=X\nY2\nZ'          # main modify, missing on release
  git checkout -q release && commit "shared: insert Y on release" $'app.js=X\nY\nZ'  # release P' (patch-identical insertion)
  echo '{"status":"conflict","paths":["app.js"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 1 ]
  [ "$(jq -r '.needs_review[0].path' <<<"$output")" = app.js ]
  [ "$(jq -r '.source_missing | length' <<<"$output")" -eq 0 ]
  [ "$(jq -r '.source_drift | length' <<<"$output")" -eq 0 ]
}

# ── resolve: fail-closed remote lookup ───────────────────────────────────────

@test "resolve: fails closed when the remote is unreachable" {
  run bash "$RESOLVE" "${BATS_TEST_TMPDIR}/does-not-exist.git"
  [ "$status" -eq 1 ]
}

# ── resolve: version_max ordering (the -alpha-vs-release edge sort -V gets wrong) ─────────────

@test "resolve: version_max ranks a plain release above its own -alpha" {
  run_fn "$RESOLVE" version_max 8.9.0 8.9.0-alpha3
  [ "$status" -eq 0 ]
  [ "$output" = 8.9.0 ]
}

@test "resolve: version_max is order-independent for release-vs-alpha" {
  run_fn "$RESOLVE" version_max 8.9.0-alpha3 8.9.0
  [ "$status" -eq 0 ]
  [ "$output" = 8.9.0 ]
}

@test "resolve: version_max picks the higher patch on the same line" {
  run_fn "$RESOLVE" version_max 8.9.0 8.9.1
  [ "$status" -eq 0 ]
  [ "$output" = 8.9.1 ]
}

@test "resolve: version_max compares across minors numerically, not lexically" {
  run_fn "$RESOLVE" version_max 8.10.0 8.9.5
  [ "$status" -eq 0 ]
  [ "$output" = 8.10.0 ]
}

@test "resolve: version_max orders alpha numbers numerically (alpha10 > alpha2)" {
  run_fn "$RESOLVE" version_max 8.9.0-alpha2 8.9.0-alpha10
  [ "$status" -eq 0 ]
  [ "$output" = 8.9.0-alpha10 ]
}

# ── resolve: RC vs final tag active-detection (the release-window blind spot boundary) ────────

@test "resolve: an RC tag does NOT retire the release branch (stays active mid-RC)" {
  # A cut RC tags the line (8.9.0-rc1) but the final X.Y.Z is not published yet. The tag regex
  # counts only X.Y.Z / X.Y.Z-alphaN, so the -rc tag is ignored and the branch stays monitored.
  make_remote "${BATS_TEST_TMPDIR}/remote" release-8.9.0 stable/8.9 tag:8.9.0-rc1
  run bash "$RESOLVE" "${BATS_TEST_TMPDIR}/remote"
  [ "$status" -eq 0 ]
  [ "$output" = $'release-8.9.0\tstable/8.9' ]
}

# release_tip <remote> <branch> <tag> [commit-date] [annotated] — add a release-only commit on
# <branch> and tag it, so the branch is NOT merged into its target. The date backdates the commit;
# "annotated" makes an annotated tag dated now instead of a lightweight one.
release_tip() {
  git -C "$1" checkout -q "$2"
  GIT_COMMITTER_DATE="${4:-$(date -R)}" git -C "$1" commit -q --allow-empty -m "[maven-release-plugin] prepare release $3"
  if [ "${5:-}" = annotated ]; then git -C "$1" tag -a -m "$3" "$3"; else git -C "$1" tag "$3"; fi
  git -C "$1" checkout -q main
}

@test "resolve: by default the final release tag retires the branch, merge-back pending or not" {
  # The nightly-fix backport gate reads the default output as "where do fixes still ship"; a tagged
  # release must not appear there, even before its merge-back.
  make_remote "${BATS_TEST_TMPDIR}/remote" release-8.9.0 release-8.9.1 stable/8.9
  release_tip "${BATS_TEST_TMPDIR}/remote" release-8.9.0 8.9.0
  run bash "$RESOLVE" "${BATS_TEST_TMPDIR}/remote"
  [ "$status" -eq 0 ]
  [ "$output" = $'release-8.9.1\tstable/8.9' ]
}

@test "resolve: a released branch already merged back drops out of the active set" {
  # 8.9.0 is tagged and its tip is already in stable/8.9 (make_remote points both at base) -> merged
  # back, so nothing is emitted.
  make_remote "${BATS_TEST_TMPDIR}/remote" release-8.9.0 stable/8.9 tag:8.9.0
  run bash "$RESOLVE" --include-pending-merge-back "${BATS_TEST_TMPDIR}/remote"
  [ "$status" -eq 0 ]
  [ -z "$output" ]
}

@test "resolve: a just-released branch stays active until merged back" {
  # 8.10.0 shape: the tag landed, the merge-back has not. Conflicts added on release day (late
  # backports, the release version bump) only show up after the tag, so the check must keep watching.
  make_remote "${BATS_TEST_TMPDIR}/remote" release-8.9.0 stable/8.9
  release_tip "${BATS_TEST_TMPDIR}/remote" release-8.9.0 8.9.0
  run bash "$RESOLVE" --include-pending-merge-back "${BATS_TEST_TMPDIR}/remote"
  [ "$status" -eq 0 ]
  [ "$output" = $'release-8.9.0\tstable/8.9' ]
}

@test "resolve: the grace window starts when the release is tagged, not at the tagged commit" {
  # An annotated tag cut today on an older commit is a fresh release; its merge-back is still due.
  make_remote "${BATS_TEST_TMPDIR}/remote" release-8.9.0 stable/8.9
  release_tip "${BATS_TEST_TMPDIR}/remote" release-8.9.0 8.9.0 "2020-01-01T00:00:00Z" annotated
  run bash "$RESOLVE" --include-pending-merge-back "${BATS_TEST_TMPDIR}/remote"
  [ "$status" -eq 0 ]
  [ "$output" = $'release-8.9.0\tstable/8.9' ]
}

@test "resolve: a released branch never merged back goes quiet after the grace window" {
  # Old leftovers like release-8.3.20 were never merged back; they must not alert forever.
  make_remote "${BATS_TEST_TMPDIR}/remote" release-8.9.0 stable/8.9
  release_tip "${BATS_TEST_TMPDIR}/remote" release-8.9.0 8.9.0 "2020-01-01T00:00:00Z"
  run bash "$RESOLVE" --include-pending-merge-back "${BATS_TEST_TMPDIR}/remote"
  [ "$status" -eq 0 ]
  [ -z "$output" ]
}

@test "resolve: a pending merge-back and a newer in-flight release on one line are both checked" {
  make_remote "${BATS_TEST_TMPDIR}/remote" release-8.9.0 release-8.9.1 stable/8.9
  release_tip "${BATS_TEST_TMPDIR}/remote" release-8.9.0 8.9.0
  run bash "$RESOLVE" --include-pending-merge-back "${BATS_TEST_TMPDIR}/remote"
  [ "$status" -eq 0 ]
  [ "$output" = $'release-8.9.0\tstable/8.9\nrelease-8.9.1\tstable/8.9' ]
}

# ── triage: automation-author / release-plugin noise filter (what kills the noise) ────────────

@test "triage: a maven-release-plugin pom bump is mechanical, not actionable" {
  commit base "pom.xml=v0"
  git checkout -q -b release && commit "[maven-release-plugin] prepare release 8.9.1" "pom.xml=release"
  git checkout -q main && commit other "pom.xml=main"
  echo '{"status":"conflict","paths":["pom.xml"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 0 ]
  [ "$(jq -r '.version_build[0]' <<<"$output")" = pom.xml ]
}

@test "triage: a github-actions-authored pom change is filtered as automation noise" {
  commit base "pom.xml=v0"
  git checkout -q -b release
  commit_as "github-actions[bot] <github-actions[bot]@users.noreply.github.com>" "bump identity image" "pom.xml=release"
  git checkout -q main && commit other "pom.xml=main"
  echo '{"status":"conflict","paths":["pom.xml"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 0 ]
  [ "$(jq -r '.version_build[0]' <<<"$output")" = pom.xml ]
}

@test "triage: a github-actions-authored source conflict is filtered as automation noise" {
  commit base "app.js=v0"
  git checkout -q -b release
  commit_as "github-actions[bot] <github-actions[bot]@users.noreply.github.com>" "update generated source" "app.js=release"
  git checkout -q main
  commit_as "github-actions[bot] <github-actions[bot]@users.noreply.github.com>" "update generated source differently" "app.js=main"
  echo '{"status":"conflict","paths":["app.js"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 0 ]
  [ "$(jq -r '.source_missing | length' <<<"$output")" -eq 0 ]
}

@test "triage: a real human dependency change on a pom is an actionable gap" {
  commit base "pom.xml=v0"
  git checkout -q -b release && commit "build: bump elasticsearch to 8.15" "pom.xml=release"
  git checkout -q main && commit other "pom.xml=main"
  echo '{"status":"conflict","paths":["pom.xml"]}' > c.json
  run_json "$TRIAGE" main release c.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.action_count' <<<"$output")" -eq 1 ]
  [ "$(jq -r '.version_build_gap[0].path' <<<"$output")" = pom.xml ]
}

# ── render: Slack Block Kit presentation (extracted from the workflow) ────────────────────────

@test "render: emits valid Block Kit JSON and neutralises Slack mention injection" {
  echo '{"release_ref":"release-8.9.0","target_ref":"stable/8.9","conflicting_paths":2,"action_count":2,"verdict":"needs a human","source_missing":[{"path":"a/b.java","owner":"@x/<@U1>","commits":[{"sha":"abc","author":"d","subject":"s <!channel>","missing_on":"target"}]}],"version_build_gap":[],"needs_review":[{"path":"a/<!here>.java","owner":"","commits":[]}],"source_drift":[],"version_build":[]}' > t.json
  run_json "$RENDER" t.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.blocks | length > 0' <<<"$output")" = true ]
  # No raw mention/link syntax may survive into the rendered message.
  [[ "$output" != *"<!here>"* ]]
  [[ "$output" != *"<!channel>"* ]]
  [[ "$output" != *"<@U1>"* ]]
  [[ "$output" == *"2 paths need a human"* ]]
}

@test "render: orders sections by what to do and keeps a reverted original with the changes to check" {
  echo '{"release_ref":"r","target_ref":"main","conflicting_paths":4,"action_count":4,"verdict":"v","source_missing":[
    {"path":"a.java","owner":"","commits":[{"sha":"aaaaaaa","author":"m","subject":"fix: release only","missing_on":"target"}]},
    {"path":"b.java","owner":"","commits":[{"sha":"bbbbbbb","author":"m","subject":"fix: backport","missing_on":"target","backport_of":"dfc0b4954d3d85cf4ae3755e625117967ee8c9ab","backport_status":"on_target"}]},
    {"path":"c.java","owner":"","commits":[{"sha":"ccccccc","author":"m","subject":"fix: reverted","missing_on":"target","backport_of":"2222222222222222222222222222222222222222","backport_status":"reverted_on_target"}]},
    {"path":"d.java","owner":"","commits":[{"sha":"ddddddd","author":"m","subject":"feat: main only","missing_on":"release"}]}],
    "version_build_gap":[],"source_drift":[],"version_build":[]}' > t.json
  run_json "$RENDER" t.json
  [ "$status" -eq 0 ]
  text="$(jq -r '[.blocks[] | select(.type == "section") | .text.text] | join("\n")' <<<"$output")"
  [[ "$text" == *':cta: 4 paths need a human: 2 to check, 1 backport, 1 on `main` only'* ]]
  # Changes that can be lost come first; the reverted original sits there, flagged.
  [[ "$text" == *'On release, not on `main`'*'fix: reverted'*':warning: reverted on `main`'*'Backports, original already on `main`'*'fix: backport'*'On `main`, not on release'*'feat: main only'* ]]
  [[ "$text" == *'fix: backport · m · b.java ← `dfc0b4954d3`'* ]]
}

@test "render: links commit SHAs when REPO_URL is set" {
  echo '{"release_ref":"r","target_ref":"main","conflicting_paths":1,"action_count":1,"verdict":"v","source_missing":[{"path":"a.java","owner":"","commits":[{"sha":"eace6029b55","author":"m","subject":"fix: x","missing_on":"target","backport_of":"dfc0b4954d3d85cf4ae3755e625117967ee8c9ab","backport_status":"on_target"}]}],"version_build_gap":[],"source_drift":[],"version_build":[]}' > t.json
  run bash -c 'REPO_URL=https://github.com/camunda/camunda bash "$1" "$2" 2>/dev/null' _ "$RENDER" t.json
  [ "$status" -eq 0 ]
  [[ "$output" == *"<https://github.com/camunda/camunda/commit/eace6029b55|eace6029b55>"* ]]
  [[ "$output" == *"<https://github.com/camunda/camunda/commit/dfc0b4954d3d85cf4ae3755e625117967ee8c9ab|dfc0b4954d3>"* ]]
}

@test "render: discloses unlisted conflicts and leaves unattributed ones to merge-back" {
  # 8.10.0 shape: one actionable path with no commit, plus a mechanical pom conflict.
  echo '{"release_ref":"release-8.10.0","target_ref":"stable/8.10","conflicting_paths":2,"action_count":1,"verdict":"v","source_missing":[{"path":".github/workflows/ci.yml","owner":"@camunda/monorepo-devops-team","commits":[]}],"version_build_gap":[],"needs_review":[],"source_drift":[],"version_build":["pom.xml"]}' > t.json
  run_json "$RENDER" t.json
  [ "$status" -eq 0 ]
  [[ "$output" == *"Not shown: 1 version-bump or text-drift path."* ]]
  [[ "$output" == *"*Unexplained*: resolve at merge-back"* ]]
  [[ "$output" == *"• ci.yml (@camunda/monorepo-devops-team)"* ]]
}

@test "render: one line per commit with its file count and owners" {
  # release-8.11.0-alpha2 shape: one fix touched 7 conflicting files and was listed 7 times.
  echo '{"release_ref":"r","target_ref":"main","conflicting_paths":3,"action_count":3,"verdict":"v","source_missing":[{"path":"a.java","owner":"@t/one","commits":[{"sha":"c1","author":"d","subject":"fix: one","missing_on":"target"}]},{"path":"b.java","owner":"@t/two","commits":[{"sha":"c1","author":"d","subject":"fix: one","missing_on":"target"}]},{"path":"c.java","owner":"","commits":[{"sha":"c2","author":"d","subject":"fix: two","missing_on":"target"}]}],"version_build_gap":[],"source_drift":[],"version_build":[]}' > t.json
  run_json "$RENDER" t.json
  [ "$status" -eq 0 ]
  [ "$(grep -o 'fix: one' <<<"$output" | wc -l)" -eq 1 ]
  [[ "$output" == *'fix: one · d · 2 files (@t/one, @t/two)'* ]]
}

@test "render: a commit conflicting on source and build files is one line, in its source section" {
  echo '{"release_ref":"r","target_ref":"main","conflicting_paths":2,"action_count":2,"verdict":"v","source_missing":[{"path":"src/App.java","owner":"@t/app","commits":[{"sha":"c1","author":"d","subject":"fix: mixed","missing_on":"target"}]}],"version_build_gap":[{"path":"pom.xml","owner":"@t/build","commits":[{"sha":"c1","author":"d","subject":"fix: mixed","missing_on":"target"}]}],"source_drift":[],"version_build":[]}' > t.json
  run_json "$RENDER" t.json
  [ "$status" -eq 0 ]
  [ "$(grep -o 'fix: mixed' <<<"$output" | wc -l)" -eq 1 ]
  [[ "$output" == *'fix: mixed · d · 2 files (@t/app, @t/build)'* ]]
  [[ "$output" != *"Build changes"* ]]
}

@test "render: flags truncation when a section has more than max_items commits" {
  paths=$(jq -nc '[range(16) | {path:("p"+(.|tostring)+".java"), owner:"", commits:[{sha:("c"+(.|tostring)),author:"d",subject:"s",missing_on:"target"}]}]')
  jq -nc --argjson paths "$paths" '{
    release_ref:"r", target_ref:"t", conflicting_paths:16, action_count:16, verdict:"v",
    source_missing:$paths, version_build_gap:[], source_drift:[], version_build:[]
  }' > t.json
  RUN_URL=https://example.test/run run_json "$RENDER" t.json
  [ "$status" -eq 0 ]
  [[ "$output" == *"…and 1 more in the run log"* ]]
  [[ "$output" == *":warning: Partial list"* ]]
}

@test "render: every section full of long lines stays within Slack's block and section limits" {
  # Long subjects and owners force several blocks per section; prove the total never exceeds 50
  # blocks and no section exceeds 3000 chars.
  long=$(printf 'x%.0s' {1..300})
  paths=$(jq -nc --arg long "$long" '[range(30) | {path:("p"+(.|tostring)+".java"), owner:("@camunda/"+$long), commits:[{sha:("c"+(.|tostring)),author:$long,subject:$long,missing_on:"target"}]}]')
  ahead=$(jq -c 'map(.commits[0].missing_on = "release" | .commits[0].sha += "r")' <<<"$paths")
  review=$(jq -c 'map(.commits = [])' <<<"$paths")
  jq -nc --argjson paths "$paths" --argjson ahead "$ahead" --argjson review "$review" '{
    release_ref:"r", target_ref:"t", conflicting_paths:120, action_count:120, verdict:"v",
    source_missing:($paths + $ahead), version_build_gap:$paths, needs_review:$review,
    source_drift:[], version_build:[]
  }' > t.json
  run_json "$RENDER" t.json
  [ "$status" -eq 0 ]
  [ "$(jq -r '.blocks | length <= 50' <<<"$output")" = true ]
  [ "$(jq -r '[.blocks[] | select(.type == "section") | .text.text | length] | max <= 3000' <<<"$output")" = true ]
  [[ "$output" == *":warning: Partial list"* ]]
}
