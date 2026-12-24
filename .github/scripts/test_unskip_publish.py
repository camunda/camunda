"""Tests for unskip-publish.sh, run end to end: the push goes to a local bare
repository and gh is a stub, so the cell result is read as the finalize job
reads it."""

import json
import os
import subprocess
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "unskip-publish.sh"
REPO = "camunda/camunda"
BRANCH = "auto/unskip-test"
SPEC = "tests/operate/x.spec.ts"
PATCHED = f"qa/c8-orchestration-cluster-e2e-test-suite/{SPEC}"
SOURCE = ("import {test} from '@playwright/test';\n" + "\n" * 8
          + "test('m', async () => {\n  await a();\n  test.skip(flag, 'bug');\n  await b();\n});\n")
CHANGE = (f"diff --git a/{PATCHED} b/{PATCHED}\n--- a/{PATCHED}\n+++ b/{PATCHED}\n"
          "@@ -10,5 +10,4 @@\n test('m', async () => {\n   await a();\n"
          "-  test.skip(flag, 'bug');\n   await b();\n });\n")
# gh lists no reviews and, unless told otherwise, no earlier commits.
GH = """#!/bin/sh
case "$*" in
  *"/commits?"*"&path="*)
    [ -n "$GH_FAIL_FILE" ] && { echo "HTTP 502" >&2; exit 1; }
    echo "$*" >> "$GH_LOG"
    echo "${GH_FILE_SHAS:-[]}" ;;
  *"/commits?"*)
    [ -n "$GH_FAIL_COMMITS" ] && { echo "HTTP 502" >&2; exit 1; }
    if [ -n "$GH_HISTORY" ]; then
      printf "%s\n" "$GH_HISTORY"
    elif [ -n "$GH_FULL_PAGE" ]; then
      python3 -c 'import json; print(json.dumps([{"sha": "%040d" % i, "commit": {}} for i in range(100)]))'
    else
      echo '[]'
    fi ;;
  *) ;;
esac
"""


def report(status):
    expected = 1 if status == "expected" else 0
    return {"suites": [{"title": "x.spec.ts", "file": "operate/x.spec.ts", "specs": [
        {"title": "m", "line": 10, "file": "operate/x.spec.ts",
         "tests": [{"projectName": "chromium", "status": status, "expectedStatus": "passed"}]}]}],
        "stats": {"expected": expected, "unexpected": 1 - expected}, "errors": []}


def git(*args, cwd=None):
    return subprocess.run(["git", *args], cwd=cwd, check=True, capture_output=True, text=True).stdout.strip()


def publish(tmp_path, after="green", env_extra=None, baseline="skipped"):
    origin = tmp_path / "origin.git"
    work = tmp_path / "seed"
    git("init", "--quiet", "--bare", str(origin))
    git("init", "--quiet", "-b", BRANCH, str(work))
    (work / PATCHED).parent.mkdir(parents=True)
    (work / PATCHED).write_text(SOURCE)
    git("add", ".", cwd=work)
    git("-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "--quiet", "-m", "seed", cwd=work)
    git("push", "--quiet", str(origin), f"HEAD:refs/heads/{BRANCH}", cwd=work)
    start = git("rev-parse", "HEAD", cwd=work)

    out = tmp_path / "agent-output"
    out.mkdir()
    marker = {"path": SPEC, "line": 12}
    files = {
        "status.json": {"run": True, "baseline": "red", "after": after, "start_sha": start,
                        "agent_step": "success"},
        "cell-plan.json": {"spec_paths": [SPEC], "unskipped_tests": [], "manual_markers": [marker]},
        "unskip-meta.json": {"root_cause": "the skip hid a fixed bug",
                             "manual_markers": [dict(marker, outcome="unskipped-green")]},
        "baseline-results.json": report(baseline) | {"stats": {"expected": 0, "unexpected": 1}},
    }
    if after:
        files["after-results.json"] = report("expected")
        (out / "change.patch").write_text(CHANGE)
    for name, data in files.items():
        (out / name).write_text(json.dumps(data))
    bin_dir = tmp_path / "bin"
    bin_dir.mkdir()
    (bin_dir / "gh").write_text(GH)
    (bin_dir / "gh").chmod(0o755)

    env = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
    env.update({
        "PATH": f"{bin_dir}:{env['PATH']}", "HOME": str(tmp_path),
        "GIT_CONFIG_GLOBAL": "/dev/null", "GIT_CONFIG_NOSYSTEM": "1",
        "GIT_CONFIG_COUNT": "1", "GIT_CONFIG_KEY_0": f"url.file://{origin}.insteadOf",
        "GIT_CONFIG_VALUE_0": f"https://github.com/{REPO}.git",
        "GH_TOKEN": "x", "GH_LOG": str(tmp_path / "gh.log"), "GIT_PUSH_HEADER": "X-Test: 1", "REPO": REPO, "BRANCH": BRANCH,
        "PR_NUMBER": "1", "VERSION": "main", "CELL": "es", "CATEGORY": "e2e", "DATABASE": "es",
        "TASKLIST_MODE": "v2", "RUN_URL": "https://example.com/run", "AGENT_RESULT": "success",
    })
    env.update(env_extra or {})
    result = tmp_path / "cell" / "result.json"
    run = subprocess.run(["bash", str(SCRIPT), str(out), str(result)], env=env,
                         capture_output=True, text=True, check=True)
    tip = git("--git-dir", str(origin), "rev-parse", f"refs/heads/{BRANCH}")
    return json.loads(result.read_text()), run.stdout, start, tip, origin


def test_the_cell_that_pushes_a_repair_records_its_test_and_commit(tmp_path):
    result, _, start, tip, origin = publish(tmp_path)
    assert result["pushed"] is True
    assert tip != start
    assert result["manual_markers"] == [{
        "path": SPEC, "line": 12, "resolved": True, "outcome": "unskipped-green", "note": "",
        "commit": tip, "tests": [{"file": "operate/x.spec.ts", "titles": ["m"]}]}]
    message = git("--git-dir", str(origin), "log", "-1", "--format=%B", tip)
    assert json.loads(message.splitlines()[-1].removeprefix("Unskip-Marker: ")) == {
        "path": SPEC, "line": 12, "file": "operate/x.spec.ts", "tests": [["m"]]}


def test_a_cell_that_cannot_list_the_commits_warns(tmp_path):
    result, stdout, start, tip, _ = publish(tmp_path, after="", env_extra={"GH_FAIL_COMMITS": "1"})
    assert f"::warning::could not list the commits of {start}" in stdout
    assert tip == start
    assert result["manual_markers"][0]["resolved"] is False
    assert result["history_error"] == "unavailable"


def test_a_full_history_page_with_a_marker_unresolved_is_reported(tmp_path):
    result, stdout, start, _, _ = publish(tmp_path, after="", env_extra={"GH_FULL_PAGE": "1"})
    assert f"::warning::only the latest 100 commits of {start} were read" in stdout
    assert result["history_error"] == "truncated"


def test_a_readable_history_records_no_history_error(tmp_path):
    result, _, _, _, _ = publish(tmp_path)
    assert result["history_error"] is None


def earlier_repair(sha):
    who = {"name": "qa-processes[bot]", "email": "x@example.com"}
    evidence = {"path": SPEC, "line": 12, "file": "operate/x.spec.ts", "tests": [["m"]]}
    return {"sha": sha, "author": {"login": "qa-processes[bot]"}, "committer": {"login": "qa-processes[bot]"},
            "commit": {"author": who, "committer": who,
                       "message": "test: repair stale un-skipped tests (unskip main, es)\n\nx\n\n"
                                  "Unskip-Marker: " + json.dumps(evidence) + "\n"}}


def test_an_earlier_repair_counts_until_a_person_changes_its_file(tmp_path):
    history = json.dumps([{"sha": "revert", "commit": {}}, earlier_repair("abc")])
    (tmp_path / "kept").mkdir()
    (tmp_path / "reverted").mkdir()
    kept, _, _, _, _ = publish(tmp_path / "kept", after="", baseline="expected",
                               env_extra={"GH_HISTORY": history, "GH_FILE_SHAS": '["abc"]'})
    assert kept["manual_markers"][0]["outcome"] == "repaired-earlier"
    assert "path=qa%2Fc8-orchestration-cluster-e2e-test-suite%2Ftests%2Foperate%2Fx.spec.ts" in (
        tmp_path / "kept" / "gh.log").read_text()
    reverted, _, _, _, _ = publish(tmp_path / "reverted", after="", baseline="expected",
                                   env_extra={"GH_HISTORY": history, "GH_FILE_SHAS": '["revert", "abc"]'})
    assert reverted["manual_markers"][0]["resolved"] is False


def test_a_cell_that_cannot_list_a_marker_files_commits_warns(tmp_path):
    result, stdout, _, _, _ = publish(tmp_path, after="", baseline="expected",
                                      env_extra={"GH_HISTORY": json.dumps([earlier_repair("abc")]),
                                                 "GH_FAIL_FILE": "1"})
    assert f"::warning::could not list the commits that changed {SPEC}" in stdout
    assert result["manual_markers"][0]["resolved"] is False
    assert result["history_error"] == "unavailable"


def test_a_failed_file_lookup_is_not_reported_as_a_full_page(tmp_path):
    page = [{"sha": "%040d" % i, "commit": {}} for i in range(100)]
    result, _, _, _, _ = publish(tmp_path, after="", baseline="expected",
                                 env_extra={"GH_HISTORY": json.dumps(page), "GH_FAIL_FILE": "1"})
    assert result["history_error"] == "unavailable"
