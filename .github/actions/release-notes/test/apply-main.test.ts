import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { test } from 'node:test';
import type { TestContext } from 'node:test';

const VERSION = '8.10.14';

/**
 * Runs the apply entrypoint as the action runner would, with real apply on and
 * GitHub stubbed: issue 2 already carries the label, and every number in
 * `forbidden` answers a bare 403.
 */
function applyForReal(t: TestContext, forbidden: readonly number[]) {
  const directory = mkdtempSync(join(tmpdir(), 'release-notes-apply-main-'));
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  writeFileSync(join(directory, 'labels.json'), JSON.stringify({ schemaVersion: '2.0.0', version: VERSION, issues: [1, 2, 3], pullRequests: [10] }));
  writeFileSync(join(directory, 'comments.json'), JSON.stringify({ schemaVersion: '2.0.0', version: VERSION, entries: [] }));
  const preload = join(directory, 'github.cjs');
  writeFileSync(preload, `
const forbidden = ${JSON.stringify(forbidden)};
globalThis.fetch = async (url, init) => {
  const { pathname } = new URL(url);
  const method = init?.method ?? 'GET';
  if (method === 'GET' && pathname === '/repos/camunda/camunda/issues') return new Response(JSON.stringify([{ number: 2 }]), { status: 200 });
  if (method === 'GET' && pathname.startsWith('/repos/camunda/camunda/labels/')) return new Response('{}', { status: 200 });
  const add = /^\\/repos\\/camunda\\/camunda\\/issues\\/(\\d+)\\/labels$/.exec(pathname);
  if (method === 'POST' && add) {
    return forbidden.includes(Number(add[1])) ? new Response('Resource not accessible by integration', { status: 403 }) : new Response('[]', { status: 200 });
  }
  throw new Error('Unexpected request: ' + method + ' ' + url);
};
`);
  const output = join(directory, 'output');
  const result = spawnSync(process.execPath, ['--import', require.resolve('tsx'), '--require', preload, resolve(__dirname, '../src/apply-main.ts')], {
    cwd: directory,
    env: {
      ...process.env,
      GITHUB_REPOSITORY: 'camunda/camunda',
      GITHUB_OUTPUT: output,
      GITHUB_STEP_SUMMARY: join(directory, 'summary'),
      INPUT_TOKEN: 'test-token',
      'INPUT_INPUT-DIR': directory,
      'INPUT_DRY-RUN': 'false',
    },
    encoding: 'utf8',
    timeout: 30_000,
  });
  assert.ifError(result.error);
  return {
    status: result.status,
    stdout: result.stdout,
    outputs: parseOutputs(readFileSync(output, 'utf8')),
    applyResult: JSON.parse(readFileSync(join(directory, 'apply-result.json'), 'utf8')) as { schemaVersion: string; failed: { number: number }[] },
    summary: readFileSync(join(directory, 'summary'), 'utf8'),
  };
}

/** The GITHUB_OUTPUT heredoc protocol: `name<<delimiter`, value lines, delimiter. */
function parseOutputs(text: string): Record<string, string> {
  const outputs: Record<string, string> = {};
  const lines = text.split('\n');
  for (let index = 0; index < lines.length; index++) {
    const match = /^([^<]+)<<(.+)$/.exec(lines[index]!);
    if (!match) continue;
    const end = lines.indexOf(match[2]!, index + 1);
    outputs[match[1]!] = lines.slice(index + 1, end).join('\n');
    index = end;
  }
  return outputs;
}

test('should report what a real apply wrote and pass when every item was labelled', (t) => {
  // given GitHub accepts every write (nothing is forbidden)
  // when
  const result = applyForReal(t, []);

  // then
  assert.equal(result.status, 0, result.stdout);
  assert.deepEqual(result.outputs, { compared: 'false', applied: '3', failed: '0' });
  assert.equal(result.applyResult.schemaVersion, '1.0.0');
  assert.deepEqual(result.applyResult.failed, []);
  assert.match(result.summary, /Release-notes apply: 8\.10\.14/);
});

test('should fail the step and name the unlabelled items when some could not be labelled', (t) => {
  // given GitHub forbids labelling issue 3
  // when
  const result = applyForReal(t, [3]);

  // then the rest were labelled, and the failure is visible in every channel
  assert.equal(result.status, 1, result.stdout);
  assert.deepEqual(result.outputs, { compared: 'false', applied: '2', failed: '1' });
  assert.deepEqual(result.applyResult.failed.map((failure) => failure.number), [3]);
  assert.match(result.stdout, /::error::1 item could not be labelled version:8\.10\.14; they are listed in the job summary and apply-result\.json\./);
  assert.doesNotMatch(result.stdout, /::warning::.*could not be labelled/, 'reported once, by the error');
  assert.match(result.summary, /- \[#3\]\(https:\/\/github\.com\/camunda\/camunda\/issues\/3\) \(issue\) · GitHub API HTTP 403/);
});
