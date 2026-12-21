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


def confirm(tmp_path, markers, claims, patch_text, baseline, after, pushed="true", verdict="green"):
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
                          str(files["after.json"]), pushed, verdict],
                         capture_output=True, text=True, check=True).stdout
    return json.loads(out)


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
