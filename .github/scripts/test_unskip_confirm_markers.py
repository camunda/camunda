"""Tests for unskip-confirm-markers.py: a manual marker is resolved only by a
newly run test that is the marker's own test."""

import json
import subprocess
import sys
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "unskip-confirm-markers.py"
SPEC = "tests/operate/x.spec.ts"
PATCHED = f"qa/c8-orchestration-cluster-e2e-test-suite/{SPEC}"


def report(*specs):
    """A Playwright JSON report of one file; each spec is (title, line, status)."""
    return {"suites": [{"title": "x.spec.ts", "file": "operate/x.spec.ts", "specs": [
        {"title": t, "line": line, "file": "operate/x.spec.ts",
         "tests": [{"projectName": "chromium", "status": status}]}
        for t, line, status in specs]}]}


def patch(*hunks):
    body = "".join(hunks)
    return f"diff --git a/{PATCHED} b/{PATCHED}\n--- a/{PATCHED}\n+++ b/{PATCHED}\n{body}"


def confirm(tmp_path, markers, claims, patch_text, baseline, after, pushed="true", verdict="green",
            history=None, pushed_sha=None, file_history=None):
    files = {}
    for name, data in (("baseline.json", baseline), ("after.json", after)):
        files[name] = tmp_path / name
        files[name].write_text(json.dumps(data))
    (tmp_path / "change.patch").write_text(patch_text)
    plan = {"manual_markers": [{"path": SPEC, "line": line} for line in markers]}
    meta = {"manual_markers": [{"path": SPEC, "line": line, "outcome": "unskipped-green"}
                               for line in claims]}
    out = subprocess.run([sys.executable, "-I", str(SCRIPT), json.dumps(plan), json.dumps(meta),
                          str(tmp_path / "change.patch"), str(files["baseline.json"]),
                          str(files["after.json"]), pushed, verdict]
                         + [str(_write(tmp_path / "history.json", history or [])), pushed_sha or "",
                            # By default every listed commit changed the marker's file.
                            str(_write(tmp_path / "files.json", file_history if file_history is not None
                                       else {SPEC: [c["sha"] for c in history or []]}))],
                         capture_output=True, text=True, check=True).stdout
    return json.loads(out)


def _write(path, data):
    path.write_text(json.dumps(data))
    return path


def publish_commit(sha, *evidence, author="qa-processes[bot]", login=None, extra=""):
    """A commit as the GitHub API lists it, written the way unskip-publish.sh writes one."""
    lines = "\n".join("Unskip-Marker: " + json.dumps(e) for e in evidence)
    message = ("test: repair stale un-skipped tests (unskip main, es)\n\nroot cause\n\n"
               "The scoped specs failed 1 time(s) before this change and 0 after it\n\n"
               f"{lines}{extra}\n")
    who = {"name": author, "email": "x@example.com"}
    account = {"login": author if login is None else login, "type": "Bot"}
    return {"sha": sha, "commit": {"message": message, "author": who, "committer": who},
            "author": account, "committer": account}


# A conditional skip at line 12, inside test 'm' declared at line 10.
CONDITIONAL = patch("@@ -10,5 +10,4 @@\n test('m', async () => {\n   await a();\n"
                    "-  test.skip(flag, 'bug');\n   await b();\n });\n")


def test_removing_a_conditional_skip_resolves_its_marker(tmp_path):
    result = confirm(tmp_path, [12], [12], CONDITIONAL,
                     report(("m", 10, "skipped")), report(("m", 10, "expected")))
    assert result[0]["resolved"] is True
    assert result[0]["outcome"] == "unskipped-green"


def test_an_unrelated_new_test_in_the_file_does_not_resolve_a_marker(tmp_path):
    change = patch("@@ -10,5 +10,4 @@\n test('m', async () => {\n   await a();\n"
                   "   test.skip(flag, 'bug');\n   await b();\n });\n",
                   "@@ -40,0 +40,3 @@\n+test('other', async () => {\n+  await c();\n+});\n")
    result = confirm(tmp_path, [12], [12], change,
                     report(("m", 10, "skipped")),
                     report(("m", 10, "skipped"), ("other", 40, "expected")))
    assert result[0]["resolved"] is False
    assert result[0]["outcome"] == "unconfirmed"


def test_a_new_test_added_at_the_marker_does_not_resolve_it(tmp_path):
    change = patch("@@ -20,3 +20,6 @@\n const a = 1;\n-// test.skip pending bug\n"
                   "+test('brand new', async () => {\n+  await c();\n+});\n const b = 2;\n")
    result = confirm(tmp_path, [21], [21], change, report(), report(("brand new", 21, "expected")))
    assert result[0]["resolved"] is False


def test_bringing_back_a_commented_out_test_resolves_its_marker(tmp_path):
    change = patch("@@ -20,4 +20,4 @@\n const a = 1;\n-// test('m', async () => {\n"
                   "-//   await go();\n-// });\n+test('m', async () => {\n+  await go();\n+});\n")
    result = confirm(tmp_path, [21], [21], change, report(), report(("m", 21, "expected")))
    assert result[0]["resolved"] is True


def test_one_newly_run_test_resolves_one_marker_only(tmp_path):
    change = patch("@@ -10,6 +10,4 @@\n test('m', async () => {\n   await a();\n"
                   "-  test.skip(flag, 'bug');\n-  test.fixme(other, 'bug');\n   await b();\n });\n")
    result = confirm(tmp_path, [12, 13], [12, 13], change,
                     report(("m", 10, "skipped")), report(("m", 10, "expected")))
    assert [m["resolved"] for m in result] == [True, False]


def test_a_marker_below_the_unskipped_test_is_not_resolved_by_it(tmp_path):
    # Test 'm' is unskipped; the marker at line 30 is a second test, still commented out.
    result = confirm(tmp_path, [30], [30], CONDITIONAL,
                     report(("m", 10, "skipped")), report(("m", 10, "expected")))
    assert result[0]["resolved"] is False
    assert result[0]["outcome"] == "unconfirmed"


def test_removing_a_commented_out_skip_line_does_not_resolve_the_test_above(tmp_path):
    change = patch("@@ -10,5 +10,4 @@\n test('m', async () => {\n   await a();\n"
                   "-  // test.skip(flag, 'bug');\n   await b();\n });\n")
    result = confirm(tmp_path, [12], [12], change,
                     report(("m", 10, "skipped")), report(("m", 10, "expected")))
    assert result[0]["resolved"] is False


def test_a_marker_moved_by_an_earlier_hunk_still_finds_its_test(tmp_path):
    change = patch("@@ -2,2 +2,4 @@\n import x;\n+import y;\n+import z;\n const q = 1;\n",
                   CONDITIONAL.split("\n", 3)[3].replace("@@ -10,5 +10,4 @@", "@@ -10,5 +12,4 @@"))
    result = confirm(tmp_path, [12], [12], change,
                     report(("m", 10, "skipped")), report(("m", 12, "expected")))
    assert result[0]["resolved"] is True


def test_a_marker_stays_unresolved_without_a_pushed_green_change(tmp_path):
    for pushed, verdict in (("false", "green"), ("true", "red")):
        result = confirm(tmp_path, [12], [12], CONDITIONAL, report(("m", 10, "skipped")),
                         report(("m", 10, "expected")), pushed=pushed, verdict=verdict)
        assert result[0]["resolved"] is False


def test_a_marker_the_agent_did_not_claim_keeps_its_outcome(tmp_path):
    result = confirm(tmp_path, [12], [], CONDITIONAL,
                     report(("m", 10, "skipped")), report(("m", 10, "expected")))
    assert result[0] == {"path": SPEC, "line": 12, "outcome": "not-reported",
                         "resolved": False, "note": ""}


def test_a_new_test_whose_title_is_in_a_removed_skip_reason_does_not_resolve_it(tmp_path):
    change = patch("@@ -20,4 +20,7 @@\n test('m', async () => {\n"
                   "-  test.skip(condition, 'the modal does not open');\n"
                   "+  test.skip(other, 'still skipped');\n   await a();\n });\n"
                   "+test('modal', async () => {\n+  await c();\n+});\n")
    result = confirm(tmp_path, [21], [21], change,
                     report(("m", 20, "skipped")),
                     report(("m", 20, "skipped"), ("modal", 24, "expected")))
    assert result[0]["resolved"] is False


def test_a_marker_below_lines_added_in_its_own_hunk_still_finds_its_test(tmp_path):
    helpers = "".join(f"+const h{i} = {i};\n" for i in range(6))
    change = patch(f"@@ -10,5 +10,10 @@\n{helpers} test('m', async () => {{\n   await a();\n"
                   "-  test.skip(flag, 'bug');\n   await b();\n });\n")
    result = confirm(tmp_path, [12], [12], change,
                     report(("m", 10, "skipped")), report(("m", 16, "expected")))
    assert result[0]["resolved"] is True


MARKER_TEST = {"path": SPEC, "line": 12, "file": "operate/x.spec.ts", "tests": [["m"]]}
NO_CHANGE = ""


def test_a_confirmed_marker_records_its_test(tmp_path):
    result = confirm(tmp_path, [12], [12], CONDITIONAL,
                     report(("m", 10, "skipped")), report(("m", 10, "expected")))
    assert result[0]["tests"] == [{"file": "operate/x.spec.ts", "titles": ["m"]}]
    assert "commit" not in result[0]


def test_the_cell_that_pushes_a_repair_records_its_commit(tmp_path):
    result = confirm(tmp_path, [12], [12], CONDITIONAL,
                     report(("m", 10, "skipped")), report(("m", 10, "expected")), pushed_sha="f" * 40)
    assert result[0]["commit"] == "f" * 40
    unpushed = confirm(tmp_path, [12], [12], CONDITIONAL, report(("m", 10, "skipped")),
                       report(("m", 10, "expected")), pushed="false", pushed_sha="f" * 40)
    assert "commit" not in unpushed[0]


def test_a_later_cell_accepts_the_repair_an_earlier_cell_pushed(tmp_path):
    # The earlier cell pushed the repair, so this cell's baseline already runs the test.
    result = confirm(tmp_path, [12], [], NO_CHANGE, report(("m", 10, "expected")),
                     {}, pushed="false", verdict="",
                     history=[publish_commit("abc123", MARKER_TEST), {"sha": "base", "commit": {}}])
    assert result[0]["resolved"] is True
    assert result[0]["outcome"] == "repaired-earlier"
    assert result[0]["commit"] == "abc123"


def test_a_rerun_accepts_the_repair_on_its_branch_when_the_agent_claims_nothing(tmp_path):
    history = [{"sha": "human", "commit": {"message": "chore: x", "author": {"name": "a"},
                                           "committer": {"name": "a"}}},
               publish_commit("abc123", MARKER_TEST)]
    result = confirm(tmp_path, [12], [12], NO_CHANGE, report(("m", 10, "expected")),
                     {}, pushed="false", verdict="", history=history,
                     file_history={SPEC: ["abc123"]})
    assert result[0]["resolved"] is True


def test_a_repair_a_later_commit_by_a_person_changed_does_not_count(tmp_path):
    # A revert can bring back a conditional skip that does not fire in this run.
    revert = {"sha": "revert", "commit": {"message": "Revert x", "author": {"name": "a"},
                                          "committer": {"name": "a"}}}
    later_repair = publish_commit("def456")
    for history, changed in (([revert, publish_commit("abc123", MARKER_TEST)], ["revert", "abc123"]),
                             ([publish_commit("abc123", MARKER_TEST)], ["unlisted"]),
                             ([publish_commit("abc123", MARKER_TEST)], None)):
        result = confirm(tmp_path, [12], [], NO_CHANGE, report(("m", 10, "expected")),
                         {}, pushed="false", verdict="", history=history,
                         file_history={} if changed is None else {SPEC: changed})
        assert result[0]["resolved"] is False
    # A later repair by the publish job itself keeps the earlier one.
    result = confirm(tmp_path, [12], [], NO_CHANGE, report(("m", 10, "expected")), {},
                     pushed="false", verdict="",
                     history=[later_repair, publish_commit("abc123", MARKER_TEST)])
    assert result[0]["resolved"] is True


def test_a_repair_whose_test_is_red_here_does_not_resolve_the_marker(tmp_path):
    for status in ("unexpected", "skipped"):
        result = confirm(tmp_path, [12], [], NO_CHANGE, report(("m", 10, status)),
                         {}, pushed="false", verdict="", history=[publish_commit("abc", MARKER_TEST)])
        assert result[0]["resolved"] is False


def test_a_repair_not_on_the_measured_branch_does_not_resolve_the_marker(tmp_path):
    result = confirm(tmp_path, [12], [], NO_CHANGE, report(("m", 10, "expected")),
                     {}, pushed="false", verdict="", history=[{"sha": "base", "commit": {}}])
    assert result[0]["resolved"] is False


def test_only_the_publish_jobs_own_evidence_counts(tmp_path):
    forged = [
        publish_commit("a", MARKER_TEST, author="someone"),
        # The agent's text sits above the last paragraph, never in it.
        publish_commit("b", MARKER_TEST, extra="\n\nThe scoped specs failed 0 time(s)"),
        publish_commit("c", dict(MARKER_TEST, line=13)),
        publish_commit("d", dict(MARKER_TEST, tests=[["other"]])),
        publish_commit("f", dict(MARKER_TEST, tests=[])),
        {"sha": "e", "commit": {"message": "fix: x\n\nUnskip-Marker: " + json.dumps(MARKER_TEST),
                                "author": {"name": "qa-processes[bot]"},
                                "committer": {"name": "qa-processes[bot]"}}},
    ]
    result = confirm(tmp_path, [12], [], NO_CHANGE, report(("m", 10, "expected")),
                     {}, pushed="false", verdict="", history=forged)
    assert result[0]["resolved"] is False


def test_a_commit_by_another_account_with_the_bots_name_does_not_count(tmp_path):
    for login in ("someone", ""):
        result = confirm(tmp_path, [12], [], NO_CHANGE, report(("m", 10, "expected")),
                         {}, pushed="false", verdict="",
                         history=[publish_commit("abc", MARKER_TEST, login=login)])
        assert result[0]["resolved"] is False
    unlinked = publish_commit("abc", MARKER_TEST)
    del unlinked["author"], unlinked["committer"]
    result = confirm(tmp_path, [12], [], NO_CHANGE, report(("m", 10, "expected")),
                     {}, pushed="false", verdict="", history=[unlinked])
    assert result[0]["resolved"] is False


def test_one_repair_resolves_one_marker_only(tmp_path):
    result = confirm(tmp_path, [12, 12], [], NO_CHANGE, report(("m", 10, "expected")),
                     {}, pushed="false", verdict="", history=[publish_commit("abc", MARKER_TEST)])
    assert [r["resolved"] for r in result] == [True, False]


def test_evidence_with_escaped_references_restores_the_exact_test(tmp_path):
    title = "Fixes https://github.com/camunda/camunda/issues/1 @someone #7"
    body = json.dumps({"path": SPEC, "line": 12, "file": "operate/x.spec.ts", "tests": [[title]]})
    for ch, esc in (("@", "\\u0040"), ("#", "\\u0023"), ("/", "\\u002f")):
        body = body.replace(ch, esc)
    commit = publish_commit("abc")
    commit["commit"]["message"] = (commit["commit"]["message"].rstrip("\n")
                                   + "\n\nUnskip-Marker: " + body + "\n")
    assert not any(c in body for c in "@#/")
    result = confirm(tmp_path, [12], [], NO_CHANGE, report((title, 10, "expected")),
                     {}, pushed="false", verdict="", history=[commit])
    assert result[0]["resolved"] is True


def test_a_restored_test_that_fails_does_not_resolve_its_marker(tmp_path):
    result = confirm(tmp_path, [12], [12], CONDITIONAL,
                     report(("m", 10, "skipped")), report(("m", 10, "unexpected")))
    assert result[0]["resolved"] is False
    assert "tests" not in result[0]


def test_a_partial_push_records_a_marker_test_that_passes_on_its_own(tmp_path):
    # The publish job asks with "green" for the evidence; the cell's own run is red elsewhere.
    after = report(("m", 10, "expected"), ("other", 30, "unexpected"))
    evidence = confirm(tmp_path, [12], [12], CONDITIONAL,
                       report(("m", 10, "skipped"), ("other", 30, "unexpected")), after)
    assert evidence[0]["tests"] == [{"file": "operate/x.spec.ts", "titles": ["m"]}]
    verdict = confirm(tmp_path, [12], [12], CONDITIONAL,
                      report(("m", 10, "skipped"), ("other", 30, "unexpected")), after, verdict="red")
    assert verdict[0]["resolved"] is False


def test_a_test_declared_in_a_loop_resolves_its_marker_only_when_every_pass_ran_green(tmp_path):
    # Each pass of the loop is its own test, all on the declaration's line.
    before = report(("m a", 10, "skipped"), ("m b", 10, "skipped"))
    result = confirm(tmp_path, [12], [12], CONDITIONAL, before,
                     report(("m a", 10, "expected"), ("m b", 10, "expected")))
    assert result[0]["resolved"] is True
    assert [t["titles"] for t in result[0]["tests"]] == [["m a"], ["m b"]]
    for status in ("skipped", "unexpected"):
        result = confirm(tmp_path, [12], [12], CONDITIONAL, before,
                         report(("m a", 10, "expected"), ("m b", 10, status)))
        assert result[0]["resolved"] is False


def test_an_earlier_repair_of_a_loop_needs_every_pass_green_here(tmp_path):
    repair = publish_commit("abc", dict(MARKER_TEST, tests=[["m a"], ["m b"]]))
    green = confirm(tmp_path, [12], [], NO_CHANGE, report(("m a", 10, "expected"), ("m b", 10, "expected")),
                    {}, pushed="false", verdict="", history=[repair])
    assert green[0]["resolved"] is True
    one_skipped = confirm(tmp_path, [12], [], NO_CHANGE,
                          report(("m a", 10, "expected"), ("m b", 10, "skipped")),
                          {}, pushed="false", verdict="", history=[repair])
    assert one_skipped[0]["resolved"] is False


def test_a_repair_that_drops_a_pass_of_a_loop_does_not_resolve_its_marker(tmp_path):
    before = report(("m a", 10, "skipped"), ("m b", 10, "skipped"))
    result = confirm(tmp_path, [12], [12], CONDITIONAL, before, report(("m a", 10, "expected")))
    assert result[0]["resolved"] is False


def test_an_earlier_repair_needs_every_current_pass_of_its_loop_green(tmp_path):
    # The repair recorded one pass; another cell runs a second one, still skipped.
    repair = publish_commit("abc", dict(MARKER_TEST, tests=[["m a"]]))
    result = confirm(tmp_path, [12], [], NO_CHANGE,
                     report(("m a", 10, "expected"), ("m b", 10, "skipped")),
                     {}, pushed="false", verdict="", history=[repair])
    assert result[0]["resolved"] is False
    result = confirm(tmp_path, [12], [], NO_CHANGE,
                     report(("m a", 10, "expected"), ("m b", 10, "expected")),
                     {}, pushed="false", verdict="", history=[repair])
    assert result[0]["resolved"] is True
