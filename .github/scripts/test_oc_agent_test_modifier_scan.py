"""Regression tests for oc-agent-test-modifier-scan.py.

Run: python3 -m pytest .github/scripts/test_oc_agent_test_modifier_scan.py
"""

import os
import subprocess
import sys

import pytest

SCAN = os.path.join(os.path.dirname(os.path.abspath(__file__)), "oc-agent-test-modifier-scan.py")


def scan(tmp_path, added, mode="forbid", path="tests/a.spec.ts"):
    patch = tmp_path / "change.patch"
    patch.write_text(
        f"diff --git a/{path} b/{path}\n"
        f"--- a/{path}\n"
        f"+++ b/{path}\n"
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
        "test.\ufeffskip('example', async () => {});",
        "test\ufeff.skip('example', async () => {});",
        "Object.getOwnPropertyDescriptor(test, 'sk' + 'ip')!.value('x', () => {});",
        "Object.values(test).forEach((f) => f());",
        "test.only('example', async () => {});",
        # job.fail is exempt as the Zeebe job API, so "job" must not be a test.
        "const job = test.extend({}); job('failure', async () => { job.fail(); });",
        "function mark(job) { job.fail('x'); } mark(testInfo);",
        "const helper = (job) => job.fail('x');",
        # The worker-callback exemption trusts createWorker, so it must be the suite's helper.
        "const createWorker = test.extend({}); createWorker('f', async ({}, job) => { job.fail(); });",
        "import {createWorker} from './fake'; createWorker('f', async ({}, job) => { job.fail(); });",
        "import {test as createWorker} from 'utils/zeebeClient'; createWorker('f', async ({}, job) => job.fail());",
        "const w = {createWorker: test}; w.createWorker('f', async ({}, job) => job.fail());",
        "const o = {taskHandler: async ({}, job) => job.fail()}; test('f', o.taskHandler);",
        # Spreading copies the modifiers; destructuring takes one without a member access.
        "const {['sk' + 'ip']: omit} = {...test}; omit('x', async () => {});",
        "function run({skip}) { skip('x', () => {}); } run(testInfo);",
        "const h = ({['sk' + 'ip']: s}) => s('x', () => {});",
    ],
)
def test_forbid_mode_refuses(tmp_path, added):
    assert scan(tmp_path, added) == 1


def test_job_fail_in_a_changed_zeebe_client_is_refused(tmp_path):
    assert scan(tmp_path, "return job.fail('m');", path="utils/zeebeClient.ts") == 1


@pytest.mark.parametrize(
    "added",
    [
        "const rows = Object.entries(data).map(([k, v]) => k + v);",
        "await page.getByRole('button', {name: 'Save'}).click();",
        "const body = {...defaults, description: 'only description provided'};",
        "const map = {[key]: value}; const {data} = await res.json();",
        "createWorker('type', true, {}, (job) => { if (job.variables.a) { return job.fail(`m`); } return report(job); });",
        "createWorker('type', true, {}, async job => job.fail('m'));",
        "import {deploy, createWorker} from 'utils/zeebeClient'; createWorker('t', true, {}, (job) => job.fail('m'));",
        "taskHandler: handler || ((job: any) => { return job.fail('m'); }),",
        "return job.fail('message');",
        "function w(handler?: (job: any) => any) { return job.fail('m'); }",
    ],
)
def test_forbid_mode_allows_ordinary_code(tmp_path, added):
    assert scan(tmp_path, added) == 0
