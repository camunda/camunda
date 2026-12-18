#!/usr/bin/env bash
# Checks one change the OC nightly fix agent or the unskip verify agent wrote
# (as a patch) before any job with a token or a live environment applies it.
#
# Usage: nightly-fix-check-patch.sh <patch> <kind> [<fix-meta.json>]
#   kind: fix  -- may not add test.skip/fixme/only or Playwright retries
#         skip -- may add test.skip only behind the bug annotation the
#                 publisher fills in ("// Skipped due to bug #{{BUG:<id>}}: {{BUG_URL:<id>}}"),
#                 and with <fix-meta.json> only on the test that bug names
#
# Env: OC_SCAN_ROOT, the checkout of the branch the patch applies to. The
#      modifier scan reads the files the patch edits there, for conditions
#      outside its hunks, and refuses the patch when one cannot be read.
#
# Prints the reason and exits 1 when the patch is refused, exits 0 otherwise.
# Mirrors the review round's guard in c8-orchestration-cluster-review-round.yml.
set -uo pipefail

patch=$(realpath -- "$1")
kind="$2"
meta="${3:-}"
suite="qa/c8-orchestration-cluster-e2e-test-suite"

refuse() {
  echo "$1"
  exit 1
}

[ -s "$patch" ] || refuse "the change is empty"
[ -d "${OC_SCAN_ROOT:-}" ] || refuse "no checkout of the target branch to check the change against"

allowed="^${suite}/(tests|pages|utils|resources|v2-stateless-tests)/|^${suite}/(fixtures|test-setup)\.ts$"
# Tool configuration is looked up per directory, so a dotfile, a package
# manifest, a *.config.* or a plain JavaScript file is refused even inside the
# allowed directories: a later lint or test run would load it.
tool_config='(^|/)(\.[^/]*|package\.(json5?|ya?ml)|[^/]*\.config\.[cm]?[jt]s|[^/]*\.[cm]?js)$'
# The request-validation generator writes tests, and its known-failing list
# becomes test.skip on its next run: a change to it skips tests by proxy.
generator="^${suite}/v2-stateless-tests/request-validation-test-generator/"

# Run from /, outside any repository: inside one, git apply lists only the
# paths under the current directory.
mapfile -t entries < <(cd / && git apply --numstat "$patch" 2>/dev/null | cut -f3)
# --numstat names only a rename's or copy's destination: judge its source too.
mapfile -t -O "${#entries[@]}" entries < <(sed -nE 's/^(rename|copy) from //p' "$patch")
[ "${#entries[@]}" -gt 0 ] || refuse "the patch does not parse or lists no files"
for entry in "${entries[@]}"; do
  case "$entry" in
    \"*) refuse "the patch contains a quoted path (${entry})" ;;
  esac
  # Renames print as "old => new", sometimes with braces around the
  # differing segment: both sides must be allowed.
  entry=${entry//\{/}
  entry=${entry//\}/}
  for f in ${entry//=>/ }; do
    if ! [[ "$f" =~ $allowed ]] || [[ "$f" =~ $tool_config ]] || [[ "$f" =~ $generator ]]; then
      refuse "the change touches ${f}, which it may not change"
    fi
  done
done

grep -qE '^(new file|new|old) mode 120000' "$patch" && refuse "the change adds a symlink"
# Only plain files: no submodule (160000), which publish would stage as a
# gitlink, and no executable bit or other mode change.
modes=$(grep -E '^((old|new) mode |(new file|deleted file) mode |index [0-9a-f]+\.\.[0-9a-f]+ [0-9]+$)' "$patch" || true)
if grep -qvE '^((new file|deleted file) mode|index \S+) 100644$' <<< "${modes:-new file mode 100644}"; then
  refuse "the change sets a file mode other than a plain file's"
fi
grep -qE '^(GIT binary patch|Binary files .* differ$)' "$patch" && refuse "the change carries a binary file"

# Added lines are read from the hunks: a header ends at the first @@, so a
# source line starting with "++ " is not mistaken for a "+++ b/" header.
added=$(awk '/^diff --git /{h=0} /^@@ /{h=1; next} h && /^\+/' "$patch")
# Unified CI lints an agent branch with plain `npm run lint`, which honours a
# /* eslint ... */ comment; one naming prettier options can load a plugin the
# change adds, with that job's Vault access. The suite has no such comment.
# eslint-disable comments are not configuration and stay allowed.
if sed 's/^+//' <<< "$added" | perl -0777 -ne 'exit(m{(?<![\w-])eslint(?![-\w])}s ? 0 : 1)'; then
  refuse "the change configures eslint inline"
fi

scan_mode=forbid
[ "$kind" = skip ] && scan_mode=skip
if ! reason=$(python3 "$(dirname "$0")/oc-agent-test-modifier-scan.py" "$patch" "$scan_mode" "$OC_SCAN_ROOT"); then
  refuse "${reason:-the test modifier scan failed}"
fi

skips=$(grep -cE '\b(test|it|describe)(\.[A-Za-z]+)*\.skip\b' <<< "$added" || true)
case "$kind" in
  fix)
    [ "$skips" -eq 0 ] || refuse "a fix change adds test.skip; only a product-bug skip change may"
    ;;
  skip)
    [ "$skips" -gt 0 ] || refuse "a skip change adds no test.skip"
    # Every added skip sits directly under the annotation, so each one is
    # tied to the issue the publisher files.
    annotation='^\+\s*// Skipped due to bug #\{\{BUG:[a-z0-9-]+\}\}: \{\{BUG_URL:[a-z0-9-]+\}\}\s*$'
    prev=""
    file=""
    in_hunk=""
    while IFS= read -r line; do
      case "$line" in
        "diff --git "*) in_hunk="" ;;
        "@@ "*) in_hunk=1 ;;
        "+++ b/"*) [ -n "$in_hunk" ] || file="${line#+++ b/}" ;;
      esac
      if [ -n "$in_hunk" ] && [[ "$line" =~ ^\+ ]] && grep -qE '\b(test|it|describe)(\.[A-Za-z]+)*\.skip\b' <<< "$line"; then
        grep -qE "$annotation" <<< "$prev" \
          || refuse "a test.skip is not directly under the bug annotation"
        grep -qE '\bdescribe\b' <<< "$line" \
          && refuse "a skip change may skip single tests only, not a describe block"
        # The number and the link must name the same bug, or the annotation
        # would cite one issue and link to another.
        url_bug=$(sed -E 's/.*\{\{BUG_URL:([a-z0-9-]+)\}\}.*/\1/' <<< "$prev")
        [ "$(sed -E 's/.*\{\{BUG:([a-z0-9-]+)\}\}.*/\1/' <<< "$prev")" = "$url_bug" ] \
          || refuse "a test.skip annotation names one bug and links to another"
        if [ -n "$meta" ]; then
          bug=$(sed -E 's/.*\{\{BUG:([a-z0-9-]+)\}\}.*/\1/' <<< "$prev")
          # The bug's test_name is checked against the dispatched failures when
          # the bug is filed, so a skip on that test skips only a known failure.
          # Dispatched paths are relative to testDir, which is ./tests/ on
          # stable/8.7 and stable/8.8, so the bug may name the file without it.
          title=$(jq -r --arg b "$bug" --arg f "${file#"${suite}"/}" \
            '[(.product_bugs // [])[] | select(.id == $b and (.file == $f or "tests/" + .file == $f))
              | .test_name][0] // empty' "$meta")
          [ -n "$title" ] || refuse "a test.skip in ${file} is not in the file bug ${bug} names"
          # The title is the declaration's first argument: the same string in
          # its callback would otherwise authorize skipping a different test.
          declared=$(perl -ne 'print $2 if /\.skip\(\s*([\x27"`])((?:(?!\1).)*)\1/' <<< "$line")
          [ "$declared" = "$title" ] \
            || refuse "a test.skip in ${file} does not declare the test bug ${bug} names"
        fi
      fi
      prev="$line"
    done < "$patch"
    # Any other change rides along unverified, because a skip is never run, so
    # an added line is either the annotation or a test declaration turned into
    # test.skip, and nothing else may share that line.
    decl='(test|it|describe)(\.[A-Za-z]+)*'
    while IFS= read -r line; do
      [[ "$line" =~ ^\+ ]] || continue
      grep -qE "$annotation" <<< "$line" && continue
      grep -qE "^\+\s*${decl}\.skip\(" <<< "$line" \
        || refuse "a skip change may only add skip annotations and test.skip declarations"
      [ "$(grep -oE '\.skip\b' <<< "$line" | wc -l)" -eq 1 ] \
        || refuse "a test.skip line names .skip more than once"
    done <<< "$added"
    grep -qE '^(deleted file mode|rename from|copy from|new file mode) ' "$patch" \
      && refuse "a skip change may not add, delete, rename or copy a file"
    # Each test.skip line must replace the same declaration without .skip, e.g.
    # test('x', ...) -> test.skip('x', ...), one removed line per added skip, in
    # the same file and hunk: a skip in one file may not stand in for a test
    # declaration removed from another. Each line is keyed "<file>\t<hunk>\t".
    hunk_lines() {
      awk -v sign="$1" '/^diff --git /{h=0; f=""; next}
        !h && /^\+\+\+ b\//{f=substr($0, 7); next}
        /^@@ /{h=1; n++; next}
        h && substr($0, 1, 1) == sign {print f "\t" n "\t" substr($0, 2)}' "$patch"
    }
    mapfile -t unskipped < <(hunk_lines + | grep -P "^[^\t]*\t[0-9]+\t\s*${decl}\.skip\(" \
      | sed -E 's/\.skip\(/(/')
    while IFS= read -r keyed; do
      line=${keyed#*$'\t'}
      line=${line#*$'\t'}
      grep -qE "^\s*${decl}\(" <<< "$line" \
        || refuse "a skip change removes a line that is not a test declaration: ${line:0:120}"
      found=""
      for i in "${!unskipped[@]}"; do
        if [ "${unskipped[$i]}" = "$keyed" ]; then
          found=1
          unset 'unskipped[i]'
          break
        fi
      done
      [ -n "$found" ] || refuse "a skip change removes a line that is not replaced by its test.skip in the same place: ${line:0:120}"
    done < <(hunk_lines -)
    [ "${#unskipped[@]}" -eq 0 ] \
      || refuse "a test.skip line does not replace an existing test declaration"
    ;;
  *)
    refuse "unknown change kind '${kind}'"
    ;;
esac

exit 0
