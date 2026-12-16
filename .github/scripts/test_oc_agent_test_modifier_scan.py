"""Regression tests for oc-agent-test-modifier-scan.py.

Run: python3 -m pytest .github/scripts/test_oc_agent_test_modifier_scan.py
"""

import os
import subprocess
import sys

import pytest

SCAN = os.path.join(os.path.dirname(os.path.abspath(__file__)), "oc-agent-test-modifier-scan.py")


def scan(tmp_path, added, mode="forbid"):
    patch = tmp_path / "change.patch"
    patch.write_text(
        "diff --git a/tests/a.spec.ts b/tests/a.spec.ts\n"
        "--- a/tests/a.spec.ts\n"
        "+++ b/tests/a.spec.ts\n"
        "@@ -1,1 +1,2 @@\n"
        " const x = 1;\n"
        f"+{added}\n",
        encoding="utf-8",
    )
    return subprocess.run(
        [sys.executable, "-I", SCAN, str(patch), mode], capture_output=True, text=True
    ).returncode


@pytest.mark.parametrize(
    "added",
    [
        "test.skip('example', async () => {});",
        # U+FEFF is JavaScript whitespace, but not whitespace to Python's \s.
        "test.﻿skip('example', async () => {});",
        "test﻿.skip('example', async () => {});",
        "Object.getOwnPropertyDescriptor(test, 'sk' + 'ip')!.value('x', () => {});",
        "Object.values(test).forEach((f) => f());",
        "test.only('example', async () => {});",
    ],
)
def test_forbid_mode_refuses(tmp_path, added):
    assert scan(tmp_path, added) == 1


@pytest.mark.parametrize(
    "added",
    [
        "const rows = Object.entries(data).map(([k, v]) => k + v);",
        "await page.getByRole('button', {name: 'Save'}).click();",
    ],
)
def test_forbid_mode_allows_ordinary_code(tmp_path, added):
    assert scan(tmp_path, added) == 0
