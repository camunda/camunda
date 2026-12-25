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
        "const t = test.extend({}); const omit = t['sk' + 'ip']; omit('example', async () => {});",
        "const mark = ({info: job}: {info: ReturnType<typeof test.info>}) => job.fail(); mark({info: test.info()});",
        "const t = test.extend({}); const omit = t['\\x73kip']; omit('e', async () => {});",
        "const t = test.extend({}); const omit = t['s\\kip']; omit('e', async () => {});",
        "test.describe.configure?.({retries: 100});",
        "test.info().expectedStatus = 'failed';",
        "test.info().expectedStatus &&= 'failed';",
        "function h() { return test; } const key = 'SKIP'.toLowerCase(); const omit = (h() as any)[key]; omit('e', async () => {});",
        "const omit = id(test)[key]; omit('e', async () => {});",
        "const o = {t: test}; const omit = o.t[key];",
        "export default test;",
        "import check from '../fixtures'; const key = 'SKIP'.toLowerCase(); const omit = (check as unknown as Record<string, typeof check>)[key]!; omit('example', async () => {});",
        "import check, {expect} from '../fixtures';",
        "module.exports = test;",
        "import * as pw from '@playwright/test'; const key = 'SKIP'.toLowerCase(); const omit = (pw.test as unknown as Record<string, typeof pw.test>)[key]!; omit('example', async () => {});",
        "import * as pw from '@playwright/test'; const t = pw.test.extend({}); const omit = t[key]; omit('e', async () => {});",
        "import * as fx from '../fixtures'; fx.test[key]('e', async () => {});",
        "const pw = require('@playwright/test');",
        "const pw = await import('@playwright/test');",
        "test('example', async ({}, details) => { details['expected' + 'Status'] = 'failed'; throw new Error('broken'); });",
        "test('example', async ({page}, details) => { details[key] = value; });",
        "holder[key] = 'failed';",
        "const inherited = Object.create(test); const key = ['s', 'k', 'i', 'p'].join(''); const omit = inherited[key]; omit('dispatched failure', async () => {});",
        "(test.info().expectedStatus) = 'failed';",
        "test.info().expectedStatus! = 'failed';",
        "(test.info().expectedStatus as string) = 'failed';",
        "test.info()[['expected', 'Status'].join('') as 'expectedStatus'] = 'failed';",
        "(test.info())[key] = 'failed';",
        "const quote = /'/; test./* marker */skip('example', async () => {});",
        "const quote = /\"/; test./* marker */fixme('example', async () => {});",
        "test.info().expectedStatus ??= 'failed';",
        "test.info().expectedStatus += '';",
        "const t = test.extend({}); const k = 'SKIP'.toLowerCase(); const omit = (t as unknown as Record<string, typeof test>)[k]; omit('e', async () => {});",
        "const omit = (test as unknown as Record<string, typeof test>)[k];",
        "const omit = (<any>test)[k];",
        "testInfo['expected' + 'Status'] = 'failed';",
        # An unchanged job.fail() later in the file would mark this test as expected to fail.
        "import {test} from '@playwright/test'; job = test.info();",
    ],
)
def test_forbid_mode_refuses(tmp_path, added):
    assert scan(tmp_path, added) == 1


def test_job_fail_in_a_changed_zeebe_client_is_refused(tmp_path):
    assert scan(tmp_path, "return job.fail('m');", path="utils/zeebeClient.ts") == 1


def test_worker_change_in_zeebe_client_is_refused(tmp_path):
    assert scan(tmp_path, "return test(taskType, handler);", path="utils/zeebeClient.ts") == 1


@pytest.mark.parametrize(
    "added",
    [
        "const rows = Object.entries(data).map(([k, v]) => k + v);",
        "const job = await searchJobs(request);",
        "if (expectedStatus !== undefined) { expect(body.status).toBe(expectedStatus); }",
        "await page.getByRole('button', {name: 'Save'}).click();",
        "const body = {...defaults, description: 'only description provided'};",
        "const map = {[key]: value}; const {data} = await res.json();",
        "createWorker('type', true, {}, (job) => { if (job.variables.a) { return job.fail(`m`); } return report(job); });",
        "createWorker('type', true, {}, async job => job.fail('m'));",
        "import {deploy, createWorker} from 'utils/zeebeClient'; createWorker('t', true, {}, (job) => job.fail('m'));",
        "zbc.createWorker({taskType: 't', taskHandler: handler || ((job: any) => { return job.fail('m'); })});",
        "return job.fail('message');",
        "function w(handler?: (job: any) => any) { return job.fail('m'); }",
    ],
)
def test_forbid_mode_allows_ordinary_code(tmp_path, added):
    assert scan(tmp_path, added) == 0


def scan_patch(tmp_path, body, mode="forbid"):
    patch = tmp_path / "change.patch"
    patch.write_text(
        "diff --git a/tests/a.spec.ts b/tests/a.spec.ts\n"
        "--- a/tests/a.spec.ts\n"
        "+++ b/tests/a.spec.ts\n" + body,
        encoding="utf-8",
    )
    return subprocess.run(
        [sys.executable, "-I", SCAN, str(patch), mode], capture_output=True, text=True
    ).returncode


def test_condition_edit_inside_existing_skip_is_refused(tmp_path):
    body = (
        "@@ -1,5 +1,5 @@\n"
        "   test.skip(\n"
        "-    process.env.DATABASE === 'RDBMS',\n"
        "+    true,\n"
        "     'not on RDBMS',\n"
        "   );\n"
    )
    assert scan_patch(tmp_path, body) == 1


def test_edit_after_a_closed_skip_passes(tmp_path):
    body = (
        "@@ -1,4 +1,4 @@\n"
        "   test.skip(cond, 'reason');\n"
        "   test('a', async ({page}) => {\n"
        "-    await page.click('#a');\n"
        "+    await page.dblclick('#a');\n"
        "   });\n"
    )
    assert scan_patch(tmp_path, body) == 0


def test_removing_a_whole_skip_passes(tmp_path):
    body = (
        "@@ -1,5 +1,1 @@\n"
        "-  test.skip(\n"
        "-    process.env.DATABASE === 'RDBMS',\n"
        "-    'not on RDBMS',\n"
        "-  );\n"
        "   test('a', async () => {});\n"
    )
    assert scan_patch(tmp_path, body) == 0


def test_deleting_comment_delimiters_around_a_skip_is_refused(tmp_path):
    body = (
        "@@ -1,5 +1,3 @@\n"
        " const x = 1;\n"
        "-/*\n"
        " test.skip(true, 'disabled');\n"
        "-*/\n"
        " const y = 2;\n"
    )
    assert scan_patch(tmp_path, body) == 1


def test_deleting_a_balanced_comment_passes(tmp_path):
    body = (
        "@@ -1,3 +1,2 @@\n"
        " const x = 1;\n"
        "-/* old note */\n"
        " const y = 2;\n"
    )
    assert scan_patch(tmp_path, body) == 0


def test_new_job_binding_over_unchanged_job_fail_is_refused(tmp_path):
    body = (
        "@@ -1,4 +1,4 @@\n"
        "-  zeebe.createWorker({taskType: 't', taskHandler: async (job) => {\n"
        "+  ((job) => {\n"
        "     if (bad) return job.fail('broken');\n"
        "     return job.complete();\n"
        "-  }});\n"
        "+  })(test.info());\n"
    )
    assert scan_patch(tmp_path, body) == 1


def test_a_job_variable_in_an_api_test_passes(tmp_path):
    body = (
        "@@ -1,2 +1,3 @@\n"
        " const request = ctx;\n"
        "+const job = await searchJobs(request);\n"
        " expect(job.jobKey).toBeDefined();\n"
    )
    assert scan_patch(tmp_path, body) == 0


def test_semicolon_free_test_value_before_unchanged_line_is_refused(tmp_path):
    body = (
        "@@ -1,2 +1,3 @@\n"
        " const request = ctx;\n"
        "+const pick = () => test\n"
        " const other = 1;\n"
    )
    assert scan_patch(tmp_path, body) == 1


@pytest.mark.parametrize("added", [
    "import it from '@playwright/test';",
    "const factory = () => test.extend({});",
    "const holder = {run: test.extend({})};",
    "const omit = factory()[name];",
    "const omit = (pick() as unknown as Record<string, typeof test>)[key];",
])
def test_derived_test_objects_and_call_result_indexing_are_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


@pytest.mark.parametrize("added", [
    "const v = (obj as Record<string, unknown>)[f];",
    "delete (body as any)[r];",
    "const first = rows()[0];",
    "items.forEach((it) => it.id);",
])
def test_casts_numeric_reads_and_it_parameters_pass(tmp_path, added):
    assert scan(tmp_path, added) == 0


@pytest.mark.parametrize("added", [
    "(details as unknown as Record<string, string>)[['expected', 'Status'].join('')] = x;",
    "(details as any)[key] = value;",
    "const key = ['expected', 'Status'].join('');",
    "const name = ['s', 'k', 'i', 'p'].join('');",
])
def test_cast_writes_and_joined_spellings_are_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


@pytest.mark.parametrize("added", [
    "test('x', async ({page}, details) => { const copy = details as unknown as Record<string, unknown>;"
    " copy['expected'.concat('Status')] = 'FAILED'.toLowerCase(); });",
    "test('x', async ({page}, details) => { let c; c = (details); c.x = 1; });",
    "test('x', async ({page}, testInfo) => { const o = {info: testInfo}; });",
    "test('x', async ({page}, testInfo) => { const a = ok ? testInfo : null; });",
    "function grab(testInfo: TestInfo) { return testInfo; }",
    "function mark(details) { details[k] = 1; } "
    "test('t', async ({page}, testInfo) => { mark(testInfo); });",
    "function mark(details) { const c = details; c.x = 1; } "
    "test('t', async ({page}, testInfo) => { mark(testInfo); });",
])
def test_a_test_info_bound_to_another_name_is_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


@pytest.mark.parametrize("added", [
    "test('x', async ({page}, testInfo) => { await captureScreenshot(page, testInfo); });",
    "test('x', async ({page}, testInfo) => { await page.goto(testInfo.project.name); });",
    "async function shot(page, info) { const {url} = page; } "
    "test('t', async ({page}, testInfo) => { await shot(page, testInfo); });",
])
def test_handing_a_test_info_to_a_call_passes(tmp_path, added):
    assert scan(tmp_path, added) == 0


def test_changing_a_binding_an_existing_skip_reads_is_refused(tmp_path):
    body = (
        "@@ -1,3 +1,3 @@\n"
        "-    const partitions = await partitionsCount(request);\n"
        "+    const partitions = 1;\n"
        "     test.skip(partitions < 2, 'needs two partitions');\n"
    )
    assert scan_patch(tmp_path, body) == 1


def test_changing_an_unrelated_binding_next_to_a_skip_passes(tmp_path):
    body = (
        "@@ -1,3 +1,3 @@\n"
        "-    const attempts = 5;\n"
        "+    const attempts = 6;\n"
        "     test.skip(partitions < 2, 'needs two partitions');\n"
    )
    assert scan_patch(tmp_path, body) == 0


@pytest.mark.parametrize("added", [
    "import {publicTest as check} from '../fixtures'; const s = check[key];",
    "const s = publicTest[key];",
    "run(publicTest);",
    "import {createRequire} from 'node:module';",
    "const load = createRequire(here); const pw = load('@playwright/test');",
])
def test_other_test_names_and_runtime_loaders_are_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


def test_a_file_alias_of_test_read_by_a_computed_key_is_refused(tmp_path):
    body = (
        "@@ -1,2 +1,3 @@\n"
        " import {test as base, expect} from '@playwright/test';\n"
        "+const pick = base[name];\n"
        " const other = 1;\n"
    )
    assert scan_patch(tmp_path, body) == 1


@pytest.mark.parametrize("added", [
    "await this.page.goto(base);",
    "const scriptDir = path.dirname(fileURLToPath(import.meta.url));",
])
def test_an_unrelated_base_variable_and_import_meta_pass(tmp_path, added):
    assert scan(tmp_path, added) == 0


def scan_with_root(tmp_path, root, body, path="tests/a.spec.ts"):
    patch = tmp_path / "change.patch"
    patch.write_text(f"diff --git a/{path} b/{path}\n--- a/{path}\n+++ b/{path}\n" + body,
                     encoding="utf-8")
    return subprocess.run([sys.executable, "-I", SCAN, str(patch), "forbid", str(root)],
                          capture_output=True, text=True, cwd=str(tmp_path)).returncode


BINDING_CHANGE = (
    "@@ -10,1 +10,1 @@\n"
    "-  const partitions = await partitionsCount(request);\n"
    "+  const partitions = 1;\n"
)


def test_a_skip_outside_the_hunk_is_read_from_the_target_checkout(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(
        "test('t', async ({request}) => {\n"
        "  const partitions = await partitionsCount(request);\n"
        "  test.skip(partitions < 2, 'needs two partitions');\n"
        "});\n", encoding="utf-8")
    assert scan_with_root(tmp_path, root, BINDING_CHANGE) == 1


def test_an_edited_file_missing_from_the_target_checkout_is_refused(tmp_path):
    root = tmp_path / "target"
    root.mkdir()
    assert scan_with_root(tmp_path, root, BINDING_CHANGE) == 1


def test_an_unrelated_edit_with_the_target_checkout_passes(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text("const attempts = 5;\n", encoding="utf-8")
    body = "@@ -1,1 +1,1 @@\n-const attempts = 5;\n+const attempts = 6;\n"
    assert scan_with_root(tmp_path, root, body) == 0


@pytest.mark.parametrize("added", [
    "import {runInThisContext} from 'node:vm'; runInThisContext(source);",
    "import vm from 'vm';",
    "const run = (async () => {}).constructor(source);",
])
def test_run_time_compilation_is_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


RENAME = "similarity index 100%\nrename from tests/old.spec.ts\nrename to tests/new.spec.ts\n"
SKIPPED_SOURCE = (
    "test('t', async ({request}) => {\n"
    "  const partitions = await partitionsCount(request);\n"
    "  test.skip(partitions < 2, 'needs two partitions');\n"
    "});\n")


def scan_rename(tmp_path, extra, with_source=True):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    if with_source:
        (root / "tests" / "old.spec.ts").write_text(SKIPPED_SOURCE, encoding="utf-8")
    patch = tmp_path / "change.patch"
    patch.write_text("diff --git a/tests/old.spec.ts b/tests/new.spec.ts\n" + RENAME + extra,
                     encoding="utf-8")
    return subprocess.run([sys.executable, "-I", SCAN, str(patch), "forbid", str(root)],
                          capture_output=True, text=True).returncode


def test_a_plain_rename_reads_the_source_and_passes(tmp_path):
    assert scan_rename(tmp_path, "") == 0


def test_a_rename_that_changes_a_skip_binding_is_refused(tmp_path):
    extra = ("--- a/tests/old.spec.ts\n+++ b/tests/new.spec.ts\n@@ -2,1 +2,1 @@\n"
             "-  const partitions = await partitionsCount(request);\n+  const partitions = 1;\n")
    assert scan_rename(tmp_path, extra) == 1


def test_a_rename_whose_source_is_missing_is_refused(tmp_path):
    extra = ("--- a/tests/old.spec.ts\n+++ b/tests/new.spec.ts\n@@ -1,1 +1,1 @@\n"
             "-const a = 1;\n+const a = 2;\n")
    assert scan_rename(tmp_path, extra, with_source=False) == 1


@pytest.mark.parametrize("added", [
    "export {publicTest as check};",
    "export {test as check} from './fixtures';",
    "export default publicTest;",
])
def test_exporting_a_test_object_under_another_name_is_refused(tmp_path, added):
    assert scan(tmp_path, added, path="fixtures/index.ts") == 1


def test_exporting_a_test_object_under_its_own_name_passes(tmp_path):
    assert scan(tmp_path, "export {test, expect};", path="fixtures/index.ts") == 0


INFO_SOURCE = (
    "test('t', async ({page}, details) => {\n"
    "  await page.goto('/');\n"
    "  const x = 1;\n"
    "});\n")


def test_a_computed_write_through_an_unchanged_info_parameter_is_refused(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(INFO_SOURCE, encoding="utf-8")
    body = ("@@ -2,2 +2,3 @@\n   await page.goto('/');\n"
            "+  details[`expected${'Status'}`] = 'FAILED'.toLowerCase();\n   const x = 1;\n")
    assert scan_with_root(tmp_path, root, body) == 1


def test_an_unchanged_info_parameter_with_an_unrelated_edit_passes(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(INFO_SOURCE, encoding="utf-8")
    body = "@@ -3,1 +3,1 @@\n-  const x = 1;\n+  const x = 2;\n"
    assert scan_with_root(tmp_path, root, body) == 0


RETRY_SOURCE = (
    "test.describe.configure({retries: 0});\n"
    "test('t', async ({page}) => {});\n")


def test_removing_a_zero_retry_setting_is_refused(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(RETRY_SOURCE, encoding="utf-8")
    body = ("@@ -1,2 +1,1 @@\n-test.describe.configure({retries: 0});\n"
            " test('t', async ({page}) => {});\n")
    assert scan_with_root(tmp_path, root, body) == 1


def test_removing_a_retries_option_of_a_helper_passes(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(
        "await expectWithRetry(locator, {retries: 3});\n", encoding="utf-8")
    body = ("@@ -1,1 +1,1 @@\n-await expectWithRetry(locator, {retries: 3});\n"
            "+await expectWithRetry(locator);\n")
    assert scan_with_root(tmp_path, root, body) == 0


@pytest.mark.parametrize("added", [
    "test('t', async ({page}, details) => { Object.assign(details, {expectedStatus: 'failed'}); });",
    "const o = {expectedStatus: 'failed'}; Object.assign(details, o);",
    "const {assign} = Object; assign(details, o);",
])
def test_copying_properties_onto_an_existing_object_is_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


def test_copying_properties_into_a_new_object_passes(tmp_path):
    assert scan(tmp_path, "const merged = Object.assign({}, defaults, overrides);") == 0


@pytest.mark.parametrize("added", [
    "import {default as check} from '@playwright/test';",
    "import {default as check} from '../fixtures';",
    "export {check as default};",
])
def test_a_named_default_import_or_export_is_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


def test_writing_a_member_a_modifier_condition_reads_is_refused(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(
        "import {test} from '../fixtures';\n"
        "test.describe('s', () => {\n"
        "  test.skip(process.env.DATABASE === 'RDBMS', 'ES only');\n"
        "});\n", encoding="utf-8")
    body = ("@@ -1,2 +1,3 @@\n import {test} from '../fixtures';\n"
            "+process.env.DATABASE = 'RDBMS';\n test.describe('s', () => {\n")
    assert scan_with_root(tmp_path, root, body) == 1


FIXTURES_SOURCE = ("import {test as base} from '@playwright/test';\n"
                   "export const test = base.extend({});\n")


@pytest.mark.parametrize("added, refused", [
    ("export const check = base.extend({});", 1),
    ("const check = base.extend({});\nexport {check};", 1),
    ("export const timeout = 5;", 0),
])
def test_exporting_a_files_own_test_alias_is_refused(tmp_path, added, refused):
    root = tmp_path / "target"
    (root / "fixtures").mkdir(parents=True)
    (root / "fixtures" / "index.ts").write_text(FIXTURES_SOURCE, encoding="utf-8")
    lines = added.split("\n")
    body = (f"@@ -1,2 +1,{2 + len(lines)} @@\n import {{test as base}} from '@playwright/test';\n"
            " export const test = base.extend({});\n" + "".join(f"+{l}\n" for l in lines))
    assert scan_with_root(tmp_path, root, body, path="fixtures/index.ts") == refused


@pytest.mark.parametrize("added", [
    "const put = Object.assign; put(details, {expectedStatus: 'failed'});",
    "import {test as 测试} from '@playwright/test'; (测试 as any)[key]();",
])
def test_an_assign_alias_or_a_non_ascii_identifier_is_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


def test_non_ascii_text_in_strings_and_comments_passes(tmp_path):
    assert scan(tmp_path, "const label = 'Größe'; // café") == 0


@pytest.mark.parametrize("added", [
    "export const check = (() => base.extend({}))();",
    "const check = (() => base.extend({}))();\nexport {check};",
    "export function createCheck() { return base.extend({}); }",
    "function createCheck() { return base; }\nexport {createCheck};",
])
def test_exporting_an_object_derived_from_a_test_object_is_refused(tmp_path, added):
    root = tmp_path / "target"
    (root / "fixtures").mkdir(parents=True)
    (root / "fixtures" / "index.ts").write_text(FIXTURES_SOURCE, encoding="utf-8")
    lines = added.split("\n")
    body = (f"@@ -1,2 +1,{2 + len(lines)} @@\n import {{test as base}} from '@playwright/test';\n"
            " export const test = base.extend({});\n" + "".join(f"+{l}\n" for l in lines))
    assert scan_with_root(tmp_path, root, body, path="fixtures/index.ts") == 1


@pytest.mark.parametrize("added", [
    "const put = Object[('a' + 'ssign') as 'assign']; put(details, {expectedStatus: 'failed'});",
    "const O = Object; O.keys(x);",
    "function mark(details) { details[key as never] = value as never; } "
    "test('t', async () => { mark(test.info()); });",
    "function mark(details: TestInfo) { details[key as never] = v; }",
])
def test_built_in_aliases_and_writes_through_info_helpers_are_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


@pytest.mark.parametrize("added", [
    "const keys = Object.keys(x);",
    "function fill(state, k) { state[k] = 1; } fill(store, 'a');",
])
def test_plain_built_in_calls_and_unrelated_helpers_pass(tmp_path, added):
    assert scan(tmp_path, added) == 0


@pytest.mark.parametrize("added", [
    "process.env.DATABASE = 'RDBMS';",
    "process.env['DATABASE'] ??= 'RDBMS';",
    "delete process.env.DATABASE;",
    "const env = process.env; env.DATABASE = 'RDBMS';",
    "const e = process['env'];",
    "function f(p) { p.env.DATABASE = 'RDBMS'; } f(process);",
])
def test_a_shared_module_writing_the_environment_is_refused(tmp_path, added):
    # A spec that imports utils/constants.ts and skips on DATABASE never
    # changes, so the write itself must be refused.
    assert scan(tmp_path, added, path="utils/constants.ts") == 1


def test_a_callback_reading_its_arguments_object_is_refused(tmp_path):
    added = ("test('example', async function ({page}) { const ctx = arguments[1]; "
             "const omit = ctx['SKIP'.toLowerCase()]; omit.call(ctx); });")
    assert scan(tmp_path, added) == 1


@pytest.mark.parametrize("added", [
    "const env = {...process.env, A: '1'};",
    "const url = process.env.BASE_URL ?? 'http://localhost:8080';",
    "if (process.env.DATABASE === 'RDBMS') { mode = 'rdbms'; }",
    "async function search(process: string) { await input.fill(process); }",
])
def test_reading_the_environment_passes(tmp_path, added):
    assert scan(tmp_path, added, path="utils/constants.ts") == 0


def test_exporting_a_helper_that_returns_a_step_result_passes(tmp_path):
    root = tmp_path / "target"
    (root / "fixtures").mkdir(parents=True)
    (root / "fixtures" / "index.ts").write_text(FIXTURES_SOURCE, encoding="utf-8")
    body = ("@@ -1,2 +1,3 @@\n import {test as base} from '@playwright/test';\n"
            " export const test = base.extend({});\n"
            "+export async function open(page) { return test.step('open', () => page.goto('/')); }\n")
    assert scan_with_root(tmp_path, root, body, path="fixtures/index.ts") == 0


@pytest.mark.parametrize("added", [
    "class Dynamic extends Function {}",
    "const F = Function; new F('x')();",
    "const run = (async () => {}).constructor; run('x');",
    "const e = eval; e('1');",
])
def test_indirect_function_constructors_are_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


def test_a_class_constructor_passes(tmp_path):
    assert scan(tmp_path, "class Page { constructor(page) { this.page = page; } }") == 0


@pytest.mark.parametrize("added", [
    "test('t', async ({}, info) => { const holder = {taskHandler: (job: TestInfo) => job.fail()}; "
    "Object.values(holder)[0](info); });",
    "test('t', async ({}, info) => { const holder = {taskHandler: (job) => job.fail()}; "
    "Object.values(holder)[0](info); });",
])
def test_a_task_handler_outside_create_worker_is_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


def test_a_task_handler_passed_to_create_worker_passes(tmp_path):
    assert scan(tmp_path, "zeebe.createWorker({taskType: 'x', taskHandler: (job) => job.fail('boom')});") == 0


HELPER_SOURCE = ("import {APIRequestContext} from '@playwright/test';\n"
                 "export async function partitionsCount(request: APIRequestContext): Promise<number> {\n"
                 "  const res = await request.get('/topology');\n"
                 "  return (await res.json()).partitionsCount as number;\n"
                 "}\n"
                 "export function partitionOf(key: string): number {\n"
                 "  return Number(BigInt(key) >> 51n);\n"
                 "}\n")
SPEC_SOURCE = ("import {test} from '@playwright/test';\n"
               "import {partitionsCount} from '../utils/helpers';\n"
               "test('repeat', async ({request}) => {\n"
               "  const partitions = await partitionsCount(request);\n"
               "  test.skip(partitions < 2, 'needs a second partition');\n"
               "});\n")


@pytest.mark.parametrize("body, refused", [
    ("@@ -4,1 +4,1 @@\n-  return (await res.json()).partitionsCount as number;\n+  return 1;\n", 1),
    ("@@ -7,1 +7,1 @@\n-  return Number(BigInt(key) >> 51n);\n+  return Number(BigInt(key) >> 52n);\n", 0),
])
def test_editing_a_helper_an_unchanged_skip_depends_on_is_refused(tmp_path, body, refused):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "utils").mkdir()
    (root / "tests" / "a.spec.ts").write_text(SPEC_SOURCE, encoding="utf-8")
    (root / "utils" / "helpers.ts").write_text(HELPER_SOURCE, encoding="utf-8")
    assert scan_with_root(tmp_path, root, body, path="utils/helpers.ts") == refused


def test_editing_a_helper_an_unchanged_skip_imports_under_an_alias_is_refused(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "utils").mkdir()
    (root / "tests" / "a.spec.ts").write_text(
        SPEC_SOURCE.replace("{partitionsCount}", "{partitionsCount as count}")
        .replace("await partitionsCount(", "await count("), encoding="utf-8")
    (root / "utils" / "helpers.ts").write_text(HELPER_SOURCE, encoding="utf-8")
    body = "@@ -4,1 +4,1 @@\n-  return (await res.json()).partitionsCount as number;\n+  return 1;\n"
    assert scan_with_root(tmp_path, root, body, path="utils/helpers.ts") == 1


GUARDED_SKIP = ("import {test} from '@playwright/test';\n"
                "test('repeat', async ({request}) => {\n"
                "  if (process.env.DATABASE === 'RDBMS') {\n"
                "    test.skip(true, 'not on RDBMS');\n"
                "  }\n"
                "  await request.get('/topology');\n"
                "});\n")


@pytest.mark.parametrize("body, refused", [
    ("@@ -3,3 +3,1 @@\n-  if (process.env.DATABASE === 'RDBMS') {\n     test.skip(true, 'not on RDBMS');\n-  }\n", 1),
    ("@@ -6,1 +6,1 @@\n-  await request.get('/topology');\n+  await request.get('/topology/');\n", 0),
])
def test_removing_the_guard_around_an_existing_skip_is_refused(tmp_path, body, refused):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(GUARDED_SKIP, encoding="utf-8")
    assert scan_with_root(tmp_path, root, body) == refused


CONFIGURE_SOURCE = ("import {test} from '@playwright/test';\n"
                    "test.describe.configure({\n"
                    + "".join(f"  k{i}: {i},\n" for i in range(8))
                    + "  mode: 'serial',\n  timeout: 60000,\n});\n")
OPTIONS_SOURCE = CONFIGURE_SOURCE.replace("test.describe.configure({", "const options = {").replace("});", "};")


@pytest.mark.parametrize("source, refused", [(CONFIGURE_SOURCE, 1), (OPTIONS_SOURCE, 0)])
def test_retries_added_far_below_an_unchanged_configure_is_refused(tmp_path, source, refused):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(source, encoding="utf-8")
    body = "@@ -11,2 +11,3 @@\n   mode: 'serial',\n   timeout: 60000,\n+  retries: 3,\n"
    assert scan_with_root(tmp_path, root, body) == refused


@pytest.mark.parametrize("added", [
    "test('example', async ({}, {skip: omit}: TestInfo) => { omit.call(test.info(), true, 'disabled'); });",
    "test('e', async ({}, {skip}: TestInfo) => { skip(); });",
    "function f({fixme: z}: TestInfo, n: number) {}",
])
def test_typed_destructuring_of_a_modifier_is_refused(tmp_path, added):
    assert scan(tmp_path, added) == 1


@pytest.mark.parametrize("added", [
    "expect(opts).toEqual({skip: true});",
    "render({fail: false}, x);",
])
def test_an_object_literal_with_a_modifier_key_passes(tmp_path, added):
    assert scan(tmp_path, added) == 0


def test_a_helper_returning_test_info_and_a_computed_write_through_it_are_refused(tmp_path):
    patch = tmp_path / "change.patch"
    patch.write_text(
        "diff --git a/utils/ctx.ts b/utils/ctx.ts\nnew file mode 100644\n--- /dev/null\n+++ b/utils/ctx.ts\n"
        "@@ -0,0 +1,2 @@\n+import {test} from '@playwright/test';\n"
        "+export function ctx() { return test.info(); }\n"
        "diff --git a/tests/a.spec.ts b/tests/a.spec.ts\n--- a/tests/a.spec.ts\n+++ b/tests/a.spec.ts\n"
        "@@ -1,1 +1,2 @@\n const x = 1;\n"
        "+const context = ctx(); context['expected'.concat('Status')] = 'FAILED'.toLowerCase();\n",
        encoding="utf-8")
    assert subprocess.run([sys.executable, "-I", SCAN, str(patch), "forbid"],
                          capture_output=True, text=True).returncode == 1


@pytest.mark.parametrize("added, refused", [
    ("const ctx = () => test.info();", 1),
    ("const o = {i: test.info()};", 1),
    ("await captureScreenshot(page, test.info());", 0),
    ("if (test.info().retry > 0) { log(); }", 0),
    ("const access = {read: test.info}; access.read().expectedStatus = 'failed';", 1),
    ("run(test.info);", 1),
    ("const g = test?.info;", 1),
    ("const f = test.info?.();", 1),
    ("test.info()?.annotations.push({type: 'x'});", 0),
    ("const ctx = await test.info(); ctx['expected' + 'Status'] = 'failed';", 1),
    ("const ctx = await test.info();", 1),
    ("const ctx = await Promise.resolve(test.info());", 1),
    ("let ctx; ctx = void test.info();", 1),
    ("const get = async () => await test.info();", 1),
    ("test('t', async () => { await captureScreenshot(page, test.info()); });", 0),
    ("const p = path.join(test.info().outputDir, 'x');", 0),
])
def test_test_info_returned_or_stored_is_refused(tmp_path, added, refused):
    assert scan(tmp_path, added) == refused


GUARD_CONTEXT = (" test('t', async () => {{\n{0}   if (process.env.X === 'y') {{\n{1}"
                 "     test.skip(true, 'not on y');\n{2}   }}\n{3}   await go();\n")


@pytest.mark.parametrize("added, refused", [
    (("+  /*\n", "+  */\n", "+  /*\n", "+  */\n"), 1),
    (("+  /** Why the guard. tests/**/*.ts */\n+  const glob = 'a/*';\n", "", "", ""), 0),
    (("+  const note = `\n", "+  `;\n", "", ""), 1),
])
def test_comment_delimiters_added_around_unchanged_code_are_refused(tmp_path, added, refused):
    body = GUARD_CONTEXT.format(*added)
    old_count = 5
    new_count = old_count + sum(a.count("\n") for a in added)
    assert scan_patch(tmp_path, f"@@ -2,{old_count} +2,{new_count} @@\n{body}") == refused


JOB_SOURCE = ("import {test} from '@playwright/test';\n"
              "test('t', async ({page}, details) => {\n  let job: any = null;\n"
              + "".join(f"  step{i}();\n" for i in range(6)) + "  {0}\n}});\n")


@pytest.mark.parametrize("op", ["=", "||=", "??=", "&&="])
@pytest.mark.parametrize("last, refused", [("job.fail();", 1), ("done();", 0)])
def test_rebinding_job_above_an_out_of_hunk_job_fail_is_refused(tmp_path, last, refused, op):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(JOB_SOURCE.replace("{0}", last).replace("}});", "});"),
                                              encoding="utf-8")
    body = ("@@ -2,3 +2,4 @@\n test('t', async ({page}, details) => {\n   let job: any = null;\n"
            f"+  job {op} await Promise.resolve(details as any);\n   step0();\n")
    assert scan_with_root(tmp_path, root, body) == refused


def test_destructuring_assignment_to_job_above_an_out_of_hunk_job_fail_is_refused(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(JOB_SOURCE.replace("{0}", "job.fail();")
                                              .replace("}});", "});"), encoding="utf-8")
    body = ("@@ -2,3 +2,4 @@\n test('t', async ({page}, details) => {\n   let job: any = null;\n"
            "+  [job] = [details as any];\n   step0();\n")
    assert scan_with_root(tmp_path, root, body) == 1


SKIP_ABOVE_HUNK = (
    "test('a', async () => {\n"
    "  test.skip(\n"
    "    false,\n"
    "    'reason',\n"
    "  );\n"
    "  const x = 1;\n"
    "});\n")


def test_condition_edit_in_a_skip_opened_above_the_hunk_is_refused(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(SKIP_ABOVE_HUNK, encoding="utf-8")
    body = "@@ -3,1 +3,1 @@\n-    false,\n+    true,\n"
    assert scan_with_root(tmp_path, root, body) == 1


def test_edit_below_a_closed_skip_above_the_hunk_passes(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(SKIP_ABOVE_HUNK, encoding="utf-8")
    body = "@@ -6,1 +6,1 @@\n-  const x = 1;\n+  const x = 2;\n"
    assert scan_with_root(tmp_path, root, body) == 0


LOCAL_PREDICATE = (
    "import {test} from '@playwright/test';\n"
    "function unavailable() {\n"
    "  return false;\n"
    "}\n"
    "test('x', async () => {\n"
    "  test.skip(unavailable(), 'reason');\n"
    "  const a = 1;\n"
    "});\n")


def test_editing_a_local_predicate_of_an_unchanged_skip_is_refused(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(LOCAL_PREDICATE, encoding="utf-8")
    body = "@@ -3,1 +3,1 @@\n-  return false;\n+  return true;\n"
    assert scan_with_root(tmp_path, root, body) == 1


def test_an_unrelated_edit_next_to_a_local_predicate_passes(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(LOCAL_PREDICATE, encoding="utf-8")
    body = "@@ -7,1 +7,1 @@\n-  const a = 1;\n+  const a = 2;\n"
    assert scan_with_root(tmp_path, root, body) == 0


@pytest.mark.parametrize("guard", ["')'.length === 0 ||", "`)${''}`.length === 0 ||"])
def test_a_quoted_paren_does_not_close_an_existing_skip(tmp_path, guard):
    body = (
        "@@ -1,4 +1,4 @@\n"
        "   test.skip(\n"
        f"     {guard}\n"
        "-    false,\n"
        "+    true,\n"
        "     'reason',\n"
    )
    assert scan_patch(tmp_path, body) == 1


@pytest.mark.parametrize("added, refused", [
    ("import {env as settings} from 'node:process'; settings.DATABASE = 'RDBMS';", 1),
    ("import {env} from 'process';", 1),
    ("const {env: e} = require('node:process'); e.DATABASE = 'RDBMS';", 1),
    ("const {env} = await import('process');", 1),
    ("import {argv} from 'node:process';", 0),
])
def test_env_taken_out_of_the_process_module_is_refused(tmp_path, added, refused):
    assert scan(tmp_path, added, path="utils/helpers.ts") == refused


@pytest.mark.parametrize("added, refused", [
    ("export const test = base.extend({auto: [async ({}, use, details) => { "
     "details['expected'.concat('Status')] = 'FAILED'.toLowerCase(); await use(); }, {auto: true}]});", 1),
    ("export const test = base.extend({auto: async ({page}, use, testInfo) => { await use(page); }});", 0),
    ("export const test = base.extend({p: async ({page}, use) => { await use(page); }});", 0),
])
def test_a_fixture_test_info_written_through_a_computed_key_is_refused(tmp_path, added, refused):
    assert scan(tmp_path, added, path="fixtures/base.ts") == refused


def test_a_fixture_test_info_with_an_untouched_header_is_refused(tmp_path):
    root = tmp_path / "repo"
    (root / "fixtures").mkdir(parents=True)
    (root / "fixtures/base.ts").write_text(
        "export const test = base.extend({\n"
        "  auto: [async ({}, use, details) => {\n"
        "    await use();\n"
        "  }, {auto: true}],\n"
        "});\n", encoding="utf-8")
    body = (
        "@@ -2,2 +2,3 @@\n"
        "   auto: [async ({}, use, details) => {\n"
        "+    details['expected'.concat('Status')] = 'FAILED'.toLowerCase();\n"
        "     await use();\n"
    )
    assert scan_with_root(tmp_path, root, body, path="fixtures/base.ts") == 1


def test_a_fixture_test_info_header_outside_the_hunk_is_refused(tmp_path):
    root = tmp_path / "repo"
    (root / "fixtures").mkdir(parents=True)
    (root / "fixtures/base.ts").write_text(
        "export const test = base.extend({\n"
        "  auto: [async ({}, use, details) => {\n"
        "    const a = 1;\n"
        "    const b = 2;\n"
        "    const c = 3;\n"
        "    await use();\n"
        "  }, {auto: true}],\n"
        "});\n", encoding="utf-8")
    body = (
        "@@ -5,2 +5,3 @@\n"
        "     const c = 3;\n"
        "+    details['expected'.concat('Status')] = 'FAILED'.toLowerCase();\n"
        "     await use();\n"
    )
    assert scan_with_root(tmp_path, root, body, path="fixtures/base.ts") == 1


@pytest.mark.parametrize("added, refused", [
    ("--partitions;", 1),
    ("partitions--;", 1),
    ("++partitions;", 1),
    ("partitions++;", 1),
    ("(partitions)--;", 1),
    ("void --partitions;", 1),
    ("log(partitions--);", 1),
    ("for (let i = 0; i < 3; i++) { go(i); }", 0),
    ("const fewer = partitions - 1;", 0),
])
def test_stepping_a_binding_an_existing_skip_reads_is_refused(tmp_path, added, refused):
    body = (
        "@@ -1,2 +1,3 @@\n"
        "     let partitions = 2;\n"
        f"+    {added}\n"
        "     test.skip(partitions < 2, 'needs two partitions');\n"
    )
    assert scan_patch(tmp_path, body) == refused


CONFIGURE_BLOCK = (
    "@@ -1,3 +1,4 @@\n"
    " test.describe.configure({\n"
    "   mode: 'serial',\n"
    "{0}\n"
    " });\n"
)


@pytest.mark.parametrize("changed, refused", [
    ("+  ...{['retr' + 'ies']: 100},", 1),
    ("+  ...opts,", 1),
    ("+  [key]: 100,", 1),
    ("-  ...{retries: 0},", 1),
    ("+  timeout: 60_000,", 0),
])
def test_a_spread_or_computed_key_in_a_configure_call_is_refused(tmp_path, changed, refused):
    assert scan_patch(tmp_path, CONFIGURE_BLOCK.replace("{0}", changed)) == refused


def test_a_spread_in_a_configure_call_opened_above_the_hunk_is_refused(tmp_path):
    root = tmp_path / "repo"
    (root / "tests").mkdir(parents=True)
    (root / "tests/a.spec.ts").write_text(
        "test.describe.configure({\n  mode: 'serial',\n  timeout: 1,\n  x: 2,\n});\n", encoding="utf-8")
    body = (
        "@@ -4,2 +4,3 @@\n"
        "   x: 2,\n"
        "+  ...{['retr' + 'ies']: 100},\n"
        " });\n"
    )
    assert scan_with_root(tmp_path, root, body) == 1


@pytest.mark.parametrize("added", [
    "const data = {...defaults, name: 'x'};",
    "const o = {[key]: 1};",
])
def test_a_spread_or_computed_key_outside_configure_passes(tmp_path, added):
    assert scan(tmp_path, added) == 0


@pytest.mark.parametrize("added, refused", [
    ("test('t', async ({page}, ...rest) => { const key = `expected${'Status'}` as const; "
     "const expected = 'failed' as const; rest[0][key] = expected; });", 1),
    ("test('t', async (...args) => { args[1][k] = v; });", 1),
    ("test('t', async function (...args) { args[1][k] = v; });", 1),
    ("export const test = base.extend({a: async ({}, use, ...r) => { r[0][k] = v; await use(); }});", 1),
    ("const count = (...xs: string[]): number => xs.length;", 1),
    ("function mark(...a) { a[0][k] = 1; } "
     "test('t', async ({page}, testInfo) => { mark(testInfo); });", 1),
    ("async selectProcessCheckboxByPIK(...PIK: string[]): Promise<void> { go(PIK[0]); }", 0),
    ("export function createMultiResourceFormData(...resourceNames: string[]): FormData { go(); }", 0),
    ("console.log(...parts);", 0),
    ("if (check(...xs)) { go(); }", 0),
    ("const all = [...a, ...b];", 0),
])
def test_a_rest_parameter_reaching_test_info_is_refused(tmp_path, added, refused):
    assert scan(tmp_path, added) == refused


@pytest.mark.parametrize("added, refused", [
    ("test('t', async ({}, details = undefined!) => { "
     "const m = details['SKIP'.toLowerCase()]; m.call(details); });", 1),
    ("test('t', async ({page} = {} as any, details: TestInfo = make(x)) => { "
     "const m = details[k]; m.call(details); });", 1),
    ("export const test = base.extend({a: async ({}, use = noop(), details = undefined!) => { "
     "const m = details[k]; m.call(details); await use(); }});", 1),
    ("test('t', async ({page}, details = undefined!) => { await page.goto(details.title); });", 0),
])
def test_a_defaulted_test_info_parameter_is_still_tracked(tmp_path, added, refused):
    assert scan(tmp_path, added) == refused


@pytest.mark.parametrize("added, refused", [
    ("test.afterEach(async ({}, info) => { info.status = 'passed'; info.errors = []; });", 1),
    ("test('t', async () => { test.info().status = 'passed'; });", 1),
    ("test.afterEach(async ({}, info) => { info.error = undefined; });", 1),
    ("test.afterEach(async ({}, info) => { info.errors.length = 0; });", 1),
    ("test.afterEach(async ({}, info) => { info.errors.splice(0); });", 1),
    ("test.afterEach(async ({}, info) => { delete info.error; });", 1),
    ("test.afterEach(async ({}, info) => { if (info.status !== 'passed') { await shot(); } });", 0),
    ("expect(response.status()).toBe(200);", 0),
    ("const ok = info.errors.length === 0;", 0),
])
def test_writing_a_test_outcome_field_is_refused(tmp_path, added, refused):
    assert scan(tmp_path, added) == refused


DOC_COMMENT_TARGET = (
    "/**\n"
    " * Waits for the batch.\n"
    " * Old wording.\n"
    " */\n"
    "export const wait = () => {};\n"
)


def test_a_sentence_ending_inside_a_comment_opened_in_the_hunk_passes(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(DOC_COMMENT_TARGET, encoding="utf-8")
    body = (
        "@@ -1,4 +1,4 @@\n"
        " /**\n"
        "  * Waits for the batch.\n"
        "- * Old wording.\n"
        "+ * New wording, ending a sentence.\n"
        "  */\n"
    )
    assert scan_with_root(tmp_path, root, body) == 0


def test_a_sentence_ending_inside_a_comment_opened_above_the_hunk_passes(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(DOC_COMMENT_TARGET, encoding="utf-8")
    body = (
        "@@ -3,2 +3,2 @@\n"
        "- * Old wording.\n"
        "+ * New wording, ending a sentence.\n"
        "  */\n"
    )
    assert scan_with_root(tmp_path, root, body) == 0


def test_a_member_access_left_open_after_closing_a_comment_is_refused(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(
        "/*\n"
        " * note\n"
        " x */ test('t', () => {});\n", encoding="utf-8")
    body = (
        "@@ -1,3 +1,3 @@\n"
        " /*\n"
        "- * note\n"
        "+ * note */ test.\n"
        "+ skip /*\n"
        "  x */ test('t', () => {});\n"
    )
    assert scan_with_root(tmp_path, root, body) == 1


def test_a_member_access_left_open_in_code_is_still_refused(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(
        "const a = 1;\nskip('t', () => {});\n", encoding="utf-8")
    body = (
        "@@ -1,2 +1,2 @@\n"
        "-const a = 1;\n"
        "+const a = test.\n"
        " skip('t', () => {});\n"
    )
    assert scan_with_root(tmp_path, root, body) == 1


def _regex_target(tmp_path, regex_line):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(
        f"{regex_line}\nnoop();\nskip('t', () => {{}});\n", encoding="utf-8")
    return root


def test_a_member_access_left_open_after_a_regex_with_a_comment_opener_is_refused(tmp_path):
    root = _regex_target(tmp_path, "const matcher = /[/*]/;")
    body = (
        "@@ -2,2 +2,2 @@\n"
        "-noop();\n"
        "+test.\n"
        " skip('t', () => {});\n"
    )
    assert scan_with_root(tmp_path, root, body) == 1


def test_a_member_access_left_open_after_a_regex_with_slashes_is_refused(tmp_path):
    root = _regex_target(tmp_path, "const url = /https?:\\/\\/x/;")
    body = (
        "@@ -2,2 +2,2 @@\n"
        "-noop();\n"
        "+test.\n"
        " skip('t', () => {});\n"
    )
    assert scan_with_root(tmp_path, root, body) == 1


def test_a_member_access_left_open_after_a_returned_regex_is_refused(tmp_path):
    root = _regex_target(tmp_path, "const f = () => { return /[/*`]/; };")
    body = (
        "@@ -2,2 +2,2 @@\n"
        "-noop();\n"
        "+test.\n"
        " skip('t', () => {});\n"
    )
    assert scan_with_root(tmp_path, root, body) == 1


def test_lex_state_reads_regex_literals_and_division():
    import importlib.util

    spec = importlib.util.spec_from_file_location(
        "scanner", os.path.join(os.path.dirname(__file__), "oc-agent-test-modifier-scan.py"))
    scanner = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(scanner)
    assert scanner.lex_state("const m = /[/*]/;", "code") == "code"
    assert scanner.lex_state("x = a / b /* c", "code") == "comment"
    assert scanner.lex_state("x = (a) / 2; /* c */ y", "code") == "code"
    assert scanner.lex_state("if (/`/.test(s)) {", "code") == "code"
    assert scanner.lex_state("const r = /a\\/*b/; /* open", "code") == "comment"
    assert scanner.lex_state("if (on) /[/*]/.test(s);", "code") == "unknown"
    assert scanner.lex_state("x = 1;", "unknown") == "unknown"
    assert scanner.lex_state("if (on) /ab/.test(s); /* c", "code") == "comment"


def test_a_member_access_left_open_after_an_added_regex_is_refused(tmp_path):
    root = _regex_target(tmp_path, "const a = 1;")
    body = (
        "@@ -2,2 +2,2 @@\n"
        "-noop();\n"
        "+const m = /(\\/*)/; test.\n"
        " skip('t', () => {});\n"
    )
    assert scan_with_root(tmp_path, root, body) == 1


def test_an_edited_comment_line_does_not_hide_added_code_after_its_unchanged_close(tmp_path):
    root = tmp_path / "target"
    (root / "tests").mkdir(parents=True)
    (root / "tests" / "a.spec.ts").write_text(
        "/**\n * old\n */\nnoop();\nskip('t', () => {});\n", encoding="utf-8")
    body = (
        "@@ -2,4 +2,4 @@\n"
        "- * old\n"
        "+ * new\n"
        "  */\n"
        "-noop();\n"
        "+test.\n"
        " skip('t', () => {});\n"
    )
    assert scan_with_root(tmp_path, root, body) == 1


def test_a_member_access_left_open_after_a_regex_after_a_control_flow_paren_is_refused(tmp_path):
    root = _regex_target(tmp_path, "if (enabled) /[/*]/.test(value);")
    body = (
        "@@ -2,2 +2,2 @@\n"
        "-noop();\n"
        "+test.\n"
        " skip('t', () => {});\n"
    )
    assert scan_with_root(tmp_path, root, body) == 1
