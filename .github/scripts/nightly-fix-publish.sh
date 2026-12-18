#!/usr/bin/env bash
# Publishes what the OC nightly fix agent wrote, in a job without an agent:
# files or reuses the product-bug issues, pushes the changes and opens the PRs,
# and files proposals for fixes the agent may not push.
#
# Usage: nightly-fix-publish.sh <repo-root> <agent-output-dir> <verify.json> <test_specs.json> <out.json>
#
# <repo-root> is a checkout of BASE_SHA without stored credentials; pushes
# authenticate through GIT_PUSH_HEADER. Environment: GH_TOKEN, HELM_GH_TOKEN
# (issues in camunda/camunda-platform-helm; optional), GIT_PUSH_HEADER, REPO,
# VERSION, TARGET_REF, BASE_SHA, REUSE_PR, REUSE_BRANCH, RUN_URL,
# TRIAGE_RUN_URL, NIGHTLY_RUN_URLS, MODE (tests|workflow), OPEN_BUGS (the
# open-bugs.json the agent was given).
#
# Everything the agent wrote is data here: the scripts check each patch, take
# titles and bodies as text with @-mentions defused, and choose labels from an
# allowlist. Writes {prs, product_bugs, proposals, dropped} to <out.json>.
set -uo pipefail

repo="$1"
out_dir="$2"
verify="$3"
specs="$4"
out="$5"
meta="${out_dir}/fix-meta.json"
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
checker="${here}/nightly-fix-check-patch.sh"
export OC_SCAN_ROOT="$repo"
work="$(mktemp -d)"

jq -n '{prs: [], product_bugs: [], proposals: [], dropped: []}' > "$out"
add() { jq --argjson v "$2" ".$1 += [\$v]" "$out" > "$out.tmp" && mv "$out.tmp" "$out"; }
drop() {
  echo "::warning::change $1 not published: $2" >&2
  add dropped "$(jq -cn --arg id "$1" --arg r "$2" '{id: $id, reason: $r}')"
}

# Agent text goes to GitHub only defused, and only up to a fixed length: a
# zero-width space after each @ (no notification) and after each # before a
# digit (no issue reference), and a closing keyword followed by a link is
# broken, so merging a PR cannot close an issue the agent names.
defang() {
  sed -E 's/@([A-Za-z0-9_-])/@\xe2\x80\x8b\1/g; s/#([0-9])/#\xe2\x80\x8b\1/g
          s/\b(close|fix|resolve)([sd]?|e[sd])(:?[[:space:]]+https?:)/\1\xe2\x80\x8b\2\3/gI' | head -c "${1:-20000}"
}
one_line() { tr '\n\r\t' '   ' | defang 120 | sed 's/[[:space:]]*$//'; }
# Verify details carry test titles from the agent's code.
one_line_long() { tr '\n\r\t' '   ' | defang 1500 | sed 's/[[:space:]]*$//'; }
field() { jq -r --arg id "$1" "(.changes // [])[] | select(.id == \$id) | $2 // \"\"" "$meta"; }

git -C "$repo" config user.name "qa-processes[bot]"
git -C "$repo" config user.email "qa-processes[bot]@users.noreply.github.com"
git_push() { git -C "$repo" -c "http.https://github.com/.extraheader=${GIT_PUSH_HEADER}" push origin "$@"; }
git_fetch() { git -C "$repo" fetch --no-tags origin "$@"; }

runs_md() {
  local line=""
  for u in $NIGHTLY_RUN_URLS; do line="${line}- Nightly run: ${u}"$'\n'; done
  [ -n "${TRIAGE_RUN_URL:-}" ] && line="${line}- Triage run: ${TRIAGE_RUN_URL}"$'\n'
  printf '%s- Fix agent run: %s\n' "$line" "$RUN_URL"
}

ids_of() { jq -r --arg k "$1" '(.changes // [])[] | select(type == "object" and .kind == $k) | .id // empty' "$meta"; }
has_patch() { [ -f "${out_dir}/changes/$1.patch" ]; }

# --- Product bugs -------------------------------------------------------------

label_ok='^(kind/bug|qa/automation-found|component/[a-z0-9-]+|severity/[a-z]+|likelihood/[a-z]+|affects/[0-9]+\.[0-9]+)$'

# The repositories a product bug may be filed in, each with its own App token:
# camunda/camunda for the product, camunda/camunda-platform-helm for chart and
# deploy-config bugs.
helm_repo="camunda/camunda-platform-helm"
bug_repo=""
gh_bug() {
  if [ "$bug_repo" = "$helm_repo" ]; then GH_TOKEN="${HELM_GH_TOKEN:-}" gh "$@"; else gh "$@"; fi
}

# Adds the labels of categories the issue does not carry yet: never replaces a
# label a person set.
add_missing_labels() {
  local number="$1" wanted="$2" present
  present=$(gh_bug api "repos/${bug_repo}/issues/${number}" --jq '[.labels[].name]') || return 0
  jq -r --argjson p "$present" '.[] | select((split("/")[0] + "/") as $cat
    | ($p | map(startswith($cat)) | any) | not)' <<< "$wanted" \
    | while IFS= read -r l; do
        gh_bug api "repos/${bug_repo}/issues/${number}/labels" -f "labels[]=${l}" --silent \
          || echo "::warning::could not add ${l} to ${bug_repo}#${number}"
      done
}

seen_comment() {
  printf 'Seen again by the orchestration-cluster nightly fix agent on %s.\n\n%s' "$VERSION" "$(runs_md)"
}

declare -A bug_number=() bug_url=() bug_ref=()
mapfile -t bug_ids < <(jq -r '(.product_bugs // [])[] | select(type == "object") | .id // empty' "$meta")
for bid in "${bug_ids[@]}"; do
  [[ "$bid" =~ ^[a-z0-9][a-z0-9-]{0,30}$ ]] || { drop "bug:${bid}" "invalid bug id"; continue; }
  pb=$(jq -c --arg id "$bid" '[(.product_bugs // [])[] | select(.id == $id)] | first' "$meta")
  file=$(jq -r '.file // ""' <<< "$pb")
  test_name=$(jq -r '.test_name // ""' <<< "$pb")
  # The fingerprint is the triage dispatcher's, so only a dispatched test has one.
  if ! jq -e --arg f "$file" --arg t "$test_name" 'any(.[]; .file == $f and .test_name == $t)' "$specs" >/dev/null; then
    drop "bug:${bid}" "names a test that was not dispatched"
    continue
  fi
  bug_repo=$(jq -r --arg d "$REPO" '.repo // $d' <<< "$pb")
  case "$bug_repo" in
    "$REPO") ;;
    "$helm_repo")
      if [ -z "${HELM_GH_TOKEN:-}" ]; then
        drop "bug:${bid}" "no token for ${helm_repo} in this run"
        continue
      fi
      ;;
    *)
      drop "bug:${bid}" "names ${bug_repo}, where the workflow does not file bugs"
      continue
      ;;
  esac
  fp=$(printf '%s::%s::%s' "$VERSION" "$file" "$test_name" | sha256sum | cut -c1-8)
  # qa/automation-found exists in camunda/camunda only.
  labels=$(jq -c --arg re "$label_ok" --arg helm "$([ "$bug_repo" = "$helm_repo" ] && echo true)" '
    [(.labels // [])[] | strings | select(test($re))] + ["kind/bug", "qa/automation-found"] | unique
    | if $helm == "true" then map(select(. != "qa/automation-found")) else . end' <<< "$pb")
  marker="Fingerprint: nightly-product-bug fp=${fp}"

  # Anyone can paste the marker into an issue, so a hit counts only when this
  # workflow's App opened it and the marker stands on a line of its own.
  existing=$({ gh_bug api -X GET search/issues -f q="\"nightly-product-bug fp=${fp}\" repo:${bug_repo} is:issue" \
                 2>/dev/null || echo '{}'; } \
    | jq -c --arg m "$marker" '[.items[]? | select(.user.login == "qa-processes[bot]" and .pull_request == null
                                and ((.body // "") | split("\n") | map(rtrimstr("\r")) | index($m)))]
                              | first // empty | {number, state, html_url}' 2>/dev/null || echo "")
  action=""
  if [ -n "$existing" ]; then
    number=$(jq -r .number <<< "$existing")
    if [ "$(jq -r .state <<< "$existing")" = "closed" ]; then
      gh_bug api -X PATCH "repos/${bug_repo}/issues/${number}" -f state=open --silent && action="reopened"
    else
      action="reused"
    fi
  else
    reuse=$(jq -r '.reuse_issue // empty | tostring' <<< "$pb")
    # Only an issue the agent was shown: it cannot attach notes to any other.
    if [[ "$reuse" =~ ^[0-9]+$ ]] && [ "$bug_repo" = "$REPO" ] \
       && jq -e --argjson n "$reuse" 'any(.[]; .number == $n)' "$OPEN_BUGS" >/dev/null 2>&1 \
       && [ "$(gh_bug api "repos/${bug_repo}/issues/${reuse}" \
              --jq 'select(.state == "open" and .pull_request == null and any(.labels[]; .name == "kind/bug")) | .number' \
              2>/dev/null)" = "$reuse" ]; then
      number="$reuse"
      body=$(gh_bug api "repos/${bug_repo}/issues/${number}" --jq '.body // ""')
      printf '%s\n\n%s\n' "$body" "$marker" > "${work}/body.md"
      gh_bug api -X PATCH "repos/${bug_repo}/issues/${number}" -F "body=@${work}/body.md" --silent \
        && action="linked"
    fi
  fi
  if [ -z "$action" ]; then
    title=$(jq -r '.title // ""' <<< "$pb" | one_line)
    [ -n "$title" ] || title="Nightly ${VERSION}: ${test_name}"
    { jq -r '.body // ""' <<< "$pb" | grep -v '^Fingerprint:' | defang 50000
      printf '\n\n%s\n' "$marker"; } > "${work}/body.md"
    args=(-f "title=${title}" -F "body=@${work}/body.md")
    while IFS= read -r l; do args+=(-f "labels[]=${l}"); done < <(jq -r '.[]' <<< "$labels")
    # A label the repository does not define fails the whole call (an
    # affects/<X.Y> that is not created yet): file with kind/bug, then add the
    # rest one by one.
    if number=$(gh_bug api "repos/${bug_repo}/issues" "${args[@]}" --jq .number 2>/dev/null) \
       || number=$(gh_bug api "repos/${bug_repo}/issues" -f "title=${title}" -F "body=@${work}/body.md" \
                     -f "labels[]=kind/bug" --jq .number); then
      action="filed"
      add_missing_labels "$number" "$labels"
    else
      drop "bug:${bid}" "the issue could not be filed in ${bug_repo}"
      continue
    fi
  else
    seen_comment | gh_bug api "repos/${bug_repo}/issues/${number}/comments" -F body=@- --silent || true
    add_missing_labels "$number" "$labels"
  fi
  bug_number[$bid]="$number"
  bug_url[$bid]="https://github.com/${bug_repo}/issues/${number}"
  if [ "$bug_repo" = "$REPO" ]; then bug_ref[$bid]="#${number}"; else bug_ref[$bid]="${bug_repo}#${number}"; fi
  echo "product bug ${bid}: ${action} ${bug_repo}#${number}"
  add product_bugs "$(jq -c --arg n "$number" --arg u "${bug_url[$bid]}" --arg a "$action" --arg fp "$fp" \
    --arg r "$bug_repo" \
    '{id, component, severity, affects, undetermined_fields, root_cause, suspect_commit, skipped_tests,
      repo: $r, issue_number: ($n | tonumber), issue_url: $u, action: $a, fingerprint: $fp}' <<< "$pb")"
done

# --- Branches and PRs ---------------------------------------------------------

# Applies the changes as one commit each on the current HEAD. Echoes the ids
# that went in; drops the rest with the reason.
apply_changes() {
  local kind="$1"; shift
  local id patch title
  for id in "$@"; do
    patch="${work}/${id}.patch"
    if ! git -C "$repo" apply --3way --index "$patch" 2>"${work}/apply.err"; then
      git -C "$repo" reset -q --hard HEAD
      drop "$id" "does not combine with the changes before it: $(head -c 300 "${work}/apply.err")"
      continue
    fi
    title=$(field "$id" .title | one_line | sed -E 's/^[a-z]+(\([^)]*\))?!?:[[:space:]]*//')
    [ -n "$title" ] || title="nightly ${kind} ${id}"
    if ! git -C "$repo" commit -q -m "test: ${title} (nightly ${VERSION})" -m "Change ${id} of ${RUN_URL}" >&2; then
      git -C "$repo" reset -q --hard HEAD
      drop "$id" "could not be committed"
      continue
    fi
    echo "$id"
  done
}

change_md() {
  local id="$1" v d
  v=$(jq -r --arg id "$id" '.[$id].verify // "skipped"' "$verify")
  d=$(jq -r --arg id "$id" '.[$id].detail // ""' "$verify" | one_line_long)
  printf '### %s\n\n' "$(field "$id" .title | one_line)"
  field "$id" .body | defang 8000
  printf '\n\n**Tests:**\n'
  jq -r --arg id "$id" '(.changes // [])[] | select(.id == $id) | (.tests // [])[]
    | "- `\(.file)` › \(.test_name)"' "$meta" | defang 4000
  if [ "$(field "$id" .kind)" = "fix" ]; then
    printf '\n**Live Docker Verify:** %s%s\n' "$v" "${d:+ — ${d}}"
    # The change's own code runs in the process that writes the report, so it
    # can shape its verdict: a signal for the reviewer, never a substitute.
    [ "$v" != verified ] || printf '\n_A `verified` result comes from a test run the change itself took part in, so it is not proof. Review the code._\n'
  fi
  printf '\n'
}

open_pr() {
  local branch="$1" title="$2" body_file="$3" number
  # Drafts until a person reviews them: no lexical check catches a test made
  # to pass trivially, and a verify verdict does not either.
  number=$(gh api "repos/${REPO}/pulls" -f "title=${title}" -f "head=${branch}" -f "base=${TARGET_REF}" \
    -F draft=true -F "body=@${body_file}" --jq .number) || return 1
  gh api "repos/${REPO}/issues/${number}/labels" -f "labels[]=failing-test-fix" --silent || true
  echo "$number"
}

unique_branch() {
  local name="$1"
  if git -C "$repo" ls-remote --exit-code --heads origin "$name" >/dev/null 2>&1; then
    name="${name}-${GITHUB_RUN_ID}"
  fi
  echo "$name"
}

# Fix changes: every one the verify job did not reject or find green on the base.
fix_ids=()
while IFS= read -r id; do
  [[ "$id" =~ ^[a-z0-9][a-z0-9-]{0,30}$ ]] || { drop "$id" "invalid change id"; continue; }
  has_patch "$id" || { drop "$id" "no patch was exported"; continue; }
  v=$(jq -r --arg id "$id" '.[$id].verify // "missing"' "$verify")
  case "$v" in
    # A crashed or skipped verify job leaves no verdict: nothing was shown.
    missing) drop "$id" "the verify job left no verdict for it"; continue ;;
    not-reproduced) drop "$id" "not reproduced on the unmodified base"; continue ;;
    rejected) drop "$id" "$(jq -r --arg id "$id" '.[$id].detail' "$verify" | one_line_long)"; continue ;;
    verified | unverified | skipped) ;;
    *) drop "$id" "the verify job left an unknown verdict for it"; continue ;;
  esac
  # Checked again here: the verify job's verdict is not trusted with the token.
  reason=$("$checker" "${out_dir}/changes/${id}.patch" fix) || { drop "$id" "$reason"; continue; }
  cp "${out_dir}/changes/${id}.patch" "${work}/${id}.patch"
  fix_ids+=("$id")
done < <(ids_of fix)

if [ "${#fix_ids[@]}" -gt 0 ]; then
  reused=false
  branch=""
  # The checkout is shallow; the merge below needs the branch's merge base.
  if [ -n "${REUSE_BRANCH:-}" ] \
     && git_fetch --shallow-since="$(date -u -d '90 days ago' +%Y-%m-%d)" \
          "+refs/heads/${REUSE_BRANCH}:refs/remotes/origin/${REUSE_BRANCH}" "${BASE_SHA}" >&2; then
    # The PR may hold changes no check has seen, such as a package or lint
    # config from an earlier agent; later jobs run those as the runner user.
    # Checked before the checkout, against the base, like a new change.
    git -C "$repo" diff --no-ext-diff --no-textconv --binary \
      "${BASE_SHA}...refs/remotes/origin/${REUSE_BRANCH}" > "${work}/reused.patch"
    reuse_reason=""
    if [ -s "${work}/reused.patch" ]; then
      reuse_reason=$("$checker" "${work}/reused.patch" fix) || reuse_reason="${reuse_reason:-refused}"
    fi
    if [ -n "$reuse_reason" ]; then
      echo "::warning::${REUSE_BRANCH} holds a change the fix check refuses (${reuse_reason}); opening a new PR instead"
    else
      git -C "$repo" checkout -q -B "$REUSE_BRANCH" "refs/remotes/origin/${REUSE_BRANCH}"
    fi
    # A PR reopened by triage can be behind its base. Only a fast-forward to
    # the base (never main) is taken: the reject-updates-using-merge-commit
    # check fails a PR that carries a merge commit.
    if [ -n "$reuse_reason" ]; then
      :
    elif ! git -C "$repo" merge -q --ff-only "$BASE_SHA" >&2; then
      echo "::warning::${REUSE_BRANCH} and ${TARGET_REF} have diverged; opening a new PR instead"
    # Read now, not when prepare found it: someone may have closed it since.
    elif [ "$(gh api "repos/${REPO}/pulls/${REUSE_PR}" --jq .state 2>/dev/null)" != open ]; then
      echo "::warning::#${REUSE_PR} is no longer open, or could not be read; opening a new PR instead"
    # The branch rules keep an approval through later pushes, so new agent
    # commits would sit under a person's earlier approval. A dismissed
    # approval reads DISMISSED; reviews that cannot be read count as approved.
    elif ! approvals=$(gh api --paginate "repos/${REPO}/pulls/${REUSE_PR}/reviews?per_page=100" \
             --jq '.[] | select(.state == "APPROVED") | .id' 2>/dev/null) || [ -n "$approvals" ]; then
      echo "::warning::#${REUSE_PR} has an approval, or its reviews could not be read; opening a new PR instead"
    # A reviewer may have marked the reused PR ready; new agent changes must
    # land on a draft, so a PR that cannot be returned to draft is not reused.
    elif [ "$(gh api "repos/${REPO}/pulls/${REUSE_PR}" --jq .draft 2>/dev/null)" = true ] \
         || gh pr ready "$REUSE_PR" --repo "$REPO" --undo >&2; then
      reused=true
      branch="$REUSE_BRANCH"
    else
      echo "::warning::could not return #${REUSE_PR} to draft; opening a new PR instead"
    fi
  fi
  if [ "$reused" != true ]; then
    git -C "$repo" checkout -q --detach "$BASE_SHA"
    branch=$(unique_branch "fix/nightly-${VERSION}-${fix_ids[0]}")
    git -C "$repo" checkout -q -b "$branch"
  fi
  mapfile -t applied < <(apply_changes fix "${fix_ids[@]}")
  if [ "${#applied[@]}" -gt 0 ]; then
    if git_push "HEAD:refs/heads/${branch}" >&2; then
      pr_verify=$(jq -r --argjson ids "$(printf '%s\n' "${applied[@]}" | jq -R . | jq -sc .)" '
        [.[$ids[]].verify // "skipped"] as $v
        | if any($v[]; . == "unverified") then "unverified"
          elif all($v[]; . == "verified") then "verified" else "skipped" end' "$verify")
      # Verify ran each change alone on the clean base, not together with the
      # other changes of this PR or those a reused PR already carries, so it
      # says nothing about the combined tree.
      if [ "$pr_verify" = verified ] && { [ "$reused" = true ] || [ "${#applied[@]}" -gt 1 ]; }; then
        pr_verify=partial
      fi
      { for id in "${applied[@]}"; do change_md "$id"; done; } > "${work}/changes.md"
      if [ "$reused" = true ]; then
        number="$REUSE_PR"
        { printf 'The nightly fix agent added %s change(s) for %s to this PR.\n\n' "${#applied[@]}" "$VERSION"
          cat "${work}/changes.md"; runs_md; } > "${work}/comment.md"
        gh api "repos/${REPO}/issues/${number}/comments" -F "body=@${work}/comment.md" --silent || true
      else
        if [ "${#applied[@]}" -eq 1 ]; then
          title="test: $(field "${applied[0]}" .title | one_line | sed -E 's/^[a-z]+(\([^)]*\))?!?:[[:space:]]*//') (nightly ${VERSION})"
        else
          title="test: fix ${#applied[@]} nightly ${VERSION} failures"
        fi
        { printf 'Fixes for failing orchestration-cluster nightly tests on `%s`, written by the nightly fix agent and checked by the workflow against a fresh environment (each change says how). A person reviews the diff before this leaves draft.\n\n' "$TARGET_REF"
          cat "${work}/changes.md"
          printf '## Runs\n\n'; runs_md
          printf '\n## Related issues\n\n- [x] This PR does not need a linked issue\n'; } > "${work}/pr.md"
        number=$(open_pr "$branch" "$title" "${work}/pr.md") || { echo "::error::could not open the fix PR"; number=""; }
      fi
      if [ -n "$number" ]; then
        add prs "$(jq -cn --argjson n "$number" --arg b "$branch" --arg v "$pr_verify" \
          --argjson reused "$reused" --argjson ids "$(printf '%s\n' "${applied[@]}" | jq -R . | jq -sc .)" \
          --slurpfile m "$meta" --arg repo "$REPO" '
          {number: $n, url: "https://github.com/\($repo)/pull/\($n)", owner: "camunda", repo: "camunda",
           branch: $b, kind: "fix", verify: $v, reused: $reused, changes: $ids,
           tests_fixed: [$m[0].changes[] | select(.id as $i | $ids | index($i)) | (.tests // [])[]],
           root_cause: ([$m[0].changes[] | select(.id as $i | $ids | index($i)) | .root_cause // empty] | join(" ")),
           fix: ([$m[0].changes[] | select(.id as $i | $ids | index($i)) | .title // empty] | join("; "))}')"
      fi
    else
      echo "::error::could not push ${branch}"
      for id in "${applied[@]}"; do drop "$id" "the push failed"; done
    fi
  fi
fi

# Skip changes: one PR for the night, never on a reused branch, only once
# every bug it names has an issue to point at.
skip_ids=()
while IFS= read -r id; do
  [[ "$id" =~ ^[a-z0-9][a-z0-9-]{0,30}$ ]] || { drop "$id" "invalid change id"; continue; }
  has_patch "$id" || { drop "$id" "no patch was exported"; continue; }
  reason=$("$checker" "${out_dir}/changes/${id}.patch" skip "$meta") || { drop "$id" "$reason"; continue; }
  cp "${out_dir}/changes/${id}.patch" "${work}/${id}.patch"
  missing=""
  while IFS= read -r ref; do
    if [ -z "${bug_number[$ref]:-}" ]; then
      missing="$ref"
      break
    fi
    # "#{{BUG:x}}" takes the repo-qualified ref, so a Helm bug never reads as a camunda/camunda number.
    sed -i -E "/^\+/ s|#\{\{BUG:${ref}\}\}|${bug_ref[$ref]}|g; /^\+/ s|\{\{BUG:${ref}\}\}|${bug_number[$ref]}|g; /^\+/ s|\{\{BUG_URL:${ref}\}\}|${bug_url[$ref]}|g" "${work}/${id}.patch"
  done < <(grep -oE '\{\{BUG(_URL)?:[a-z0-9-]+\}\}' "${out_dir}/changes/${id}.patch" | sed -E 's/.*:([a-z0-9-]+)\}\}/\1/' | sort -u)
  if [ -n "$missing" ]; then
    drop "$id" "bug ${missing} has no issue"
    continue
  fi
  skip_ids+=("$id")
done < <(ids_of skip)

if [ "${#skip_ids[@]}" -gt 0 ]; then
  git -C "$repo" checkout -q --detach "$BASE_SHA"
  branch=$(unique_branch "fix/nightly-${VERSION}-skip-${skip_ids[0]}")
  git -C "$repo" checkout -q -b "$branch"
  mapfile -t applied < <(apply_changes skip "${skip_ids[@]}")
  if [ "${#applied[@]}" -gt 0 ] && git_push "HEAD:refs/heads/${branch}" >&2; then
    # Only the bugs a published skip change names: a dropped change skipped nothing.
    mapfile -t skip_bugs < <(for id in "${applied[@]}"; do
      grep -oE '\{\{BUG(_URL)?:[a-z0-9-]+\}\}' "${out_dir}/changes/${id}.patch" | sed -E 's/.*:([a-z0-9-]+)\}\}/\1/'
    done | sort -u)
    issues=$(for b in "${skip_bugs[@]}"; do echo "${bug_ref[$b]}"; done | sort -u | paste -sd ' ' -)
    title="test: skip nightly ${VERSION} tests pending bug ${issues%% *}"
    { printf 'Skips tests that fail on `%s` because of a confirmed product bug, written by the nightly fix agent. Each skip names its issue; remove it when the issue is closed.\n\n' "$TARGET_REF"
      for id in "${applied[@]}"; do change_md "$id"; done
      printf '## Runs\n\n'; runs_md
      printf '\n## Related issues\n\n'
      for b in "${skip_bugs[@]}"; do echo "relates to ${bug_ref[$b]}"; done | sort -u
      # The release-notes gate reads only camunda/camunda issues.
      if ! grep -q '^#' <<< "$(for b in "${skip_bugs[@]}"; do echo "${bug_ref[$b]}"; done)"; then
        echo "- [x] This PR does not need a linked issue (no tracked issue, or it is tracked in another repository)"
      fi; } > "${work}/pr.md"
    if number=$(open_pr "$branch" "$title" "${work}/pr.md"); then
      add prs "$(jq -cn --argjson n "$number" --arg b "$branch" --arg repo "$REPO" \
        --argjson ids "$(printf '%s\n' "${applied[@]}" | jq -R . | jq -sc .)" --slurpfile m "$meta" \
        --argjson bugs "$(printf '%s\n' "${skip_bugs[@]}" | jq -R . | jq -sc 'map(select(. != ""))')" '
        {number: $n, url: "https://github.com/\($repo)/pull/\($n)", owner: "camunda", repo: "camunda",
         branch: $b, kind: "skip", verify: "skipped", reused: false, changes: $ids, bugs: $bugs,
         tests_fixed: [$m[0].changes[] | select(.id as $i | $ids | index($i)) | (.tests // [])[]]}')"
    fi
  elif [ "${#applied[@]}" -gt 0 ]; then
    for id in "${applied[@]}"; do drop "$id" "the push failed"; done
  fi
fi

# Workflow-level fixes may touch any file, workflows included, so they are
# never pushed: a branch here would run its workflows with this repository's
# secrets. A person reviews the patch in an issue instead.
stray=()
[ "${MODE:-}" = workflow ] || mapfile -t stray < <(ids_of workflow)
for id in "${stray[@]}"; do drop "$id" "a workflow change outside a workflow-mode run"; done
while [ "${MODE:-}" = workflow ] && IFS= read -r id; do
  [[ "$id" =~ ^[a-z0-9][a-z0-9-]{0,30}$ ]] || { drop "$id" "invalid change id"; continue; }
  has_patch "$id" || { drop "$id" "no patch was exported"; continue; }
  marker="nightly-workflow-fix version=${VERSION}"
  { printf 'The nightly fix agent proposes this fix for a failure of the %s nightly that produced no test results. It was not applied: a fix the agent writes outside the test suite is reviewed by a person first. Open a PR with it if it is right.\n\n' "$VERSION"
    printf '### %s\n\n' "$(field "$id" .title | one_line)"
    field "$id" .body | defang 8000
    # A fence longer than any run of tildes in the patch, so the patch cannot close it.
    longest=$(grep -oE '~+' "${out_dir}/changes/${id}.patch" | awk '{ if (length > m) m = length } END { print m + 0 }')
    fence=$(printf '~%.0s' $(seq 1 $(( longest < 4 ? 4 : longest + 1 ))))
    printf '\n\n%sdiff\n' "$fence"
    head -c 40000 "${out_dir}/changes/${id}.patch"
    printf '\n%s\n\n' "$fence"; runs_md
    printf '\n<!-- %s -->\n' "$marker"; } > "${work}/proposal.md"
  # Anyone can put the marker in an issue: reuse only one this App opened
  # whose body carries the exact marker line.
  # shellcheck disable=SC2016 # $line is a jq variable
  existing=$(gh api -X GET search/issues -f q="\"${marker}\" repo:${REPO} is:issue is:open" 2>/dev/null \
    | jq -r --arg line "<!-- ${marker} -->" \
      '[.items[]? | select(.user.login == "qa-processes[bot]")
        | select((.body // "") | split("\n") | any(. == $line))] | .[0].number // empty' \
      2>/dev/null || echo "")
  number=""
  if [ -n "$existing" ]; then
    if gh api "repos/${REPO}/issues/${existing}/comments" -F "body=@${work}/proposal.md" --silent; then
      number="$existing"
    fi
  else
    number=$(gh api "repos/${REPO}/issues" -f "title=ci: proposed fix for the ${VERSION} nightly — $(field "$id" .title | one_line)" \
      -F "body=@${work}/proposal.md" -f "labels[]=kind/task" -f "labels[]=area/build" --jq .number) || number=""
  fi
  if [ -n "$number" ]; then
    add proposals "$(jq -cn --arg id "$id" --arg u "https://github.com/${REPO}/issues/${number}" '{id: $id, issue_url: $u}')"
  else
    drop "$id" "the proposal issue could not be filed"
  fi
done < <(ids_of workflow)

cat "$out"
