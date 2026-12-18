"""Tests for nightly-fix-check-patch.sh, the guard every agent patch passes
before a job with a token or a live environment applies it."""

import subprocess
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parent / "nightly-fix-check-patch.sh"
SUITE = "qa/c8-orchestration-cluster-e2e-test-suite/tests"
TEST = "test('same', async () => {\n  await go();\n});\n"
ANNOTATION = "// Skipped due to bug #{{BUG:b1}}: {{BUG_URL:b1}}\n"


def git(root, *args):
    subprocess.run(["git", "-C", str(root), *args], check=True, capture_output=True)


PAD = "".join(f"const pad{i} = {i};\n" for i in range(8))


def check(tmp_path, change, kind="skip"):
    """Writes two identical specs, each with the same test twice far enough
    apart to land in separate hunks, commits them, applies change(dir) and
    runs the guard on the resulting patch."""
    root = tmp_path / "root"
    (root / SUITE).mkdir(parents=True)
    for name in ("a.spec.ts", "b.spec.ts"):
        (root / SUITE / name).write_text(TEST + "\n" + PAD + "\n" + TEST)
    git(root, "init", "-q")
    git(root, "add", "-A")
    git(root, "-c", "user.name=x", "-c", "user.email=x@example.invalid", "commit", "-qm", "init")
    change(root / SUITE)
    patch = tmp_path / "change.patch"
    patch.write_text(subprocess.run(["git", "-C", str(root), "diff"], capture_output=True,
                                    text=True, check=True).stdout)
    git(root, "checkout", "-q", ".")
    return subprocess.run(["bash", str(SCRIPT), str(patch), kind], capture_output=True, text=True,
                          env={"PATH": "/usr/bin:/bin", "OC_SCAN_ROOT": str(root)}, timeout=60)


def replace_first(path, old, new):
    text = path.read_text()
    path.write_text(text.replace(old, new, 1))


def test_a_skip_that_replaces_its_own_declaration_passes(tmp_path):
    def change(d):
        replace_first(d / "a.spec.ts", "test('same'", ANNOTATION + "test.skip('same'")
    result = check(tmp_path, change)
    assert result.returncode == 0, result.stdout


def test_a_skip_in_one_file_cannot_stand_in_for_a_declaration_removed_from_another(tmp_path):
    def change(d):
        replace_first(d / "a.spec.ts", "test('same'", ANNOTATION + "test.skip('same', async () => {\ntest('same'")
        replace_first(d / "b.spec.ts", "test('same', async () => {\n", "")
    result = check(tmp_path, change)
    assert result.returncode == 1
    assert "not replaced by its test.skip in the same place" in result.stdout


def test_a_skip_cannot_stand_in_for_a_declaration_removed_from_another_hunk(tmp_path):
    def change(d):
        text = (d / "a.spec.ts").read_text()
        first, rest = text.split(PAD, 1)
        first = first.replace("test('same'", ANNOTATION + "test.skip('same', async () => {\ntest('same'", 1)
        rest = rest.replace("test('same', async () => {\n", "", 1)
        (d / "a.spec.ts").write_text(first + PAD + rest)
    result = check(tmp_path, change)
    assert result.returncode == 1
    assert "not replaced by its test.skip in the same place" in result.stdout


def test_a_fix_change_may_not_add_a_skip(tmp_path):
    def change(d):
        replace_first(d / "a.spec.ts", "test('same'", "test.skip('same'")
    result = check(tmp_path, change, kind="fix")
    assert result.returncode == 1
    assert "test.skip" in result.stdout


def run_raw(tmp_path, patch_text, cwd=None, kind="fix"):
    root = tmp_path / "root"
    (root / SUITE).mkdir(parents=True, exist_ok=True)
    patch = tmp_path / "raw.patch"
    patch.write_text(patch_text)
    return subprocess.run(["bash", str(SCRIPT), str(patch), kind], capture_output=True, text=True,
                          cwd=cwd, env={"PATH": "/usr/bin:/bin", "OC_SCAN_ROOT": str(root)},
                          timeout=60)


NEW_SPEC = (f"diff --git a/{SUITE}/n.spec.ts b/{SUITE}/n.spec.ts\n"
            "new file mode {mode}\nindex 0000000..1111111\n"
            f"--- /dev/null\n+++ b/{SUITE}/n.spec.ts\n@@ -0,0 +1 @@\n+const x = 1;\n")


def test_a_plain_new_file_passes(tmp_path):
    result = run_raw(tmp_path, NEW_SPEC.replace("{mode}", "100644"))
    assert result.returncode == 0, result.stdout


@pytest.mark.parametrize("patch_text", [
    NEW_SPEC.replace("{mode}", "100755"),
    f"diff --git a/{SUITE}/a.spec.ts b/{SUITE}/a.spec.ts\nold mode 100644\nnew mode 100755\n",
    f"diff --git a/{SUITE}/sub b/{SUITE}/sub\nnew file mode 160000\nindex 0000000..1111111\n"
    f"--- /dev/null\n+++ b/{SUITE}/sub\n@@ -0,0 +1 @@\n+Subproject commit {'1' * 40}\n",
])
def test_a_mode_other_than_a_plain_file_is_refused(tmp_path, patch_text):
    result = run_raw(tmp_path, patch_text)
    assert result.returncode == 1
    assert "file mode" in result.stdout or "may not change" in result.stdout, result.stdout


def test_the_request_validation_generator_is_refused(tmp_path):
    gen = "qa/c8-orchestration-cluster-e2e-test-suite/v2-stateless-tests/request-validation-test-generator"
    patch_text = (f"diff --git a/{gen}/known-failing-tests.json b/{gen}/known-failing-tests.json\n"
                  "index 1111111..2222222 100644\n"
                  f"--- a/{gen}/known-failing-tests.json\n+++ b/{gen}/known-failing-tests.json\n"
                  "@@ -1 +1 @@\n-[]\n+[\"a\"]\n")
    target = tmp_path / "root" / gen / "known-failing-tests.json"
    target.parent.mkdir(parents=True)
    target.write_text("[]\n")
    result = run_raw(tmp_path, patch_text)
    assert result.returncode == 1
    assert "known-failing-tests.json" in result.stdout


def test_paths_outside_the_working_directory_are_still_checked(tmp_path):
    repo = tmp_path / "cwd-repo"
    (repo / "sub").mkdir(parents=True)
    git(repo, "init", "-q")
    patch_text = ("diff --git a/.github/workflows/x.yml b/.github/workflows/x.yml\n"
                  "new file mode 100644\nindex 0000000..1111111\n"
                  "--- /dev/null\n+++ b/.github/workflows/x.yml\n@@ -0,0 +1 @@\n+on: push\n"
                  + NEW_SPEC.replace("{mode}", "100644"))
    result = run_raw(tmp_path, patch_text, cwd=repo / "sub")
    assert result.returncode == 1
    assert ".github/workflows/x.yml" in result.stdout
