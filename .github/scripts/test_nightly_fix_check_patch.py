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
