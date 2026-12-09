import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, test } from 'node:test';
import type { TestContext } from 'node:test';
import { FAILED_LABEL_LIST_CAP, renderWriteReport, type WriteResult } from '../src/apply/index';
import { runApply, type ApplyDeps } from '../src/apply/run';
import { githubLabelWriter, VERSION_LABEL_COLOR, WRITE_INTERVAL_MS, WRITE_RATE_LIMIT_MIN_WAIT_MS, WRITE_WAIT_BUDGET_MS, type LabelWriter } from '../src/apply/writer';
import { fetchWithRetry } from '../src/github';

const VERSION = '8.10.14';
const LABEL = `version:${VERSION}`;

function inputDir(t: TestContext, labels: { issues: number[]; pullRequests: number[] } = { issues: [1, 2, 3], pullRequests: [10, 11] }): string {
  const directory = mkdtempSync(join(tmpdir(), 'release-notes-apply-write-'));
  t.after(() => rmSync(directory, { recursive: true, force: true }));
  writeFileSync(join(directory, 'labels.json'), JSON.stringify({ schemaVersion: '2.0.0', version: VERSION, ...labels }));
  writeFileSync(join(directory, 'comments.json'), JSON.stringify({ schemaVersion: '2.0.0', version: VERSION, entries: [] }));
  return directory;
}

interface FakeWriter extends LabelWriter {
  readonly added: number[];
  readonly ensured: string[];
}

function fakeWriter(failing: ReadonlyMap<number, string> = new Map(), ensure: () => Promise<boolean> = async () => false): FakeWriter {
  const added: number[] = [];
  const ensured: string[] = [];
  return {
    added,
    ensured,
    ensureLabel: async (label) => {
      ensured.push(label);
      return ensure();
    },
    addLabel: async (number, label) => {
      assert.equal(label, LABEL);
      const error = failing.get(number);
      if (error) throw new Error(error);
      added.push(number);
    },
  };
}

function deps(writer: LabelWriter | undefined, labelled = { issues: new Set([2]), pullRequests: new Set([11]) }): ApplyDeps {
  return {
    labelled: async (label) => {
      assert.equal(label, LABEL);
      return labelled;
    },
    issueStates: async () => {
      throw new Error('a real apply reads no issue states');
    },
    writer,
  };
}

test('should add the label only to issues and pull requests that lack it', async (t) => {
  // given issue 2 and PR 11 already carry the label
  const writer = fakeWriter();

  // when
  const result = await runApply({ inputDir: inputDir(t), dryRun: false, generateOutcome: 'success' }, deps(writer));

  // then both kinds of item go through the same add, and only the missing ones
  assert.deepEqual(writer.added, [1, 3, 10]);
  assert.deepEqual(result.written?.applied, { issues: [1, 3], pullRequests: [10] });
  assert.deepEqual(result.written?.alreadyLabelled, { issues: [2], pullRequests: [11] });
  assert.deepEqual(result.written?.failed, []);
  assert.equal(result.written?.schemaVersion, '1.0.0');
  assert.equal(result.compared, false);
  assert.equal(result.warnings.length, 0);
  assert.match(result.markdown, /Added `version:8\.10\.14` to 2 issues and 1 pull request\. 2 already carried it\. 0 failed\./);
});

test('should add nothing on a re-run where every item already carries the label', async (t) => {
  // given
  const writer = fakeWriter();
  const everything = { issues: new Set([1, 2, 3]), pullRequests: new Set([10, 11]) };

  // when
  const result = await runApply({ inputDir: inputDir(t), dryRun: false, generateOutcome: 'success' }, deps(writer, everything));

  // then
  assert.deepEqual(writer.added, []);
  assert.deepEqual(writer.ensured, [], 'no label lookup when there is nothing to add');
  assert.match(result.markdown, /Nothing to add/);
});

test('should make sure the label exists before adding it, and report a created one', async (t) => {
  // given
  const writer = fakeWriter(new Map(), async () => true);

  // when
  const result = await runApply({ inputDir: inputDir(t), dryRun: false, generateOutcome: 'success' }, deps(writer));

  // then
  assert.deepEqual(writer.ensured, [LABEL]);
  assert.equal(result.written?.labelCreated, true);
  assert.match(result.markdown, /\(label created\)/);
});

test('should still add the labels when checking the label fails, with a warning', async (t) => {
  // given
  const writer = fakeWriter(new Map(), async () => Promise.reject(new Error('HTTP 500')));

  // when
  const result = await runApply({ inputDir: inputDir(t), dryRun: false, generateOutcome: 'success' }, deps(writer));

  // then
  assert.deepEqual(writer.added, [1, 3, 10]);
  assert.match(result.warnings.join('\n'), /Could not make sure version:8\.10\.14 exists: HTTP 500/);
});

test('should label every item when the existing labels cannot be read, and say so', async (t) => {
  // given
  const writer = fakeWriter();
  const unreadable: ApplyDeps = { ...deps(writer), labelled: async () => Promise.reject(new Error('GitHub API HTTP 502 listing items labelled version:8.10.14.')) };

  // when
  const result = await runApply({ inputDir: inputDir(t), dryRun: false, generateOutcome: 'success' }, unreadable);

  // then adding is idempotent, so the items that already carry it are harmlessly included
  assert.deepEqual(writer.added, [1, 2, 3, 10, 11]);
  assert.deepEqual(result.written?.failed, []);
  assert.match(result.warnings.join('\n'), /Could not read which items already carry version:8\.10\.14, so every item is labelled: GitHub API HTTP 502/);
  assert.match(result.markdown, /⚠ Could not read which items already carry/);
  assert.equal(result.written?.warnings.length, 1);
  // every write is counted, so the report must not claim they were all new
  assert.equal(result.written?.existingLabelsRead, false);
  assert.match(result.markdown, /the existing labels could not be read, so some of them may already have carried it/);
  assert.doesNotMatch(result.markdown, /already carried it\. 0 failed/);
});

test('should warn instead of reporting "nothing to add" when labels.json lists nothing', async (t) => {
  // given a generator run that produced no items
  const writer = fakeWriter();

  // when
  const result = await runApply({ inputDir: inputDir(t, { issues: [], pullRequests: [] }), dryRun: false, generateOutcome: 'success' }, deps(writer));

  // then
  assert.deepEqual(writer.added, []);
  assert.match(result.warnings.join('\n'), /labels\.json lists no issues or pull requests/);
  assert.equal(result.markdown.split('\n').filter((line) => line.includes('labels.json lists no issues')).length, 1, 'said once, not twice');
  assert.match(result.markdown, /⚠ labels\.json lists no issues or pull requests, so nothing is labelled/);
  assert.doesNotMatch(result.markdown, /Nothing to add/);
});

test('should record a failed item and carry on with the rest', async (t) => {
  // given issue 1 cannot be labelled
  const writer = fakeWriter(new Map([[1, 'GitHub API HTTP 403 adding version:8.10.14 to #1.']]));

  // when
  const result = await runApply({ inputDir: inputDir(t), dryRun: false, generateOutcome: 'success' }, deps(writer));

  // then
  assert.deepEqual(writer.added, [3, 10]);
  assert.deepEqual(result.written?.failed, [{ target: 'issue', number: 1, error: 'GitHub API HTTP 403 adding version:8.10.14 to #1.' }]);
  assert.match(result.markdown, /Not labelled \(1\): these do not carry `version:8\.10\.14`/);
  assert.match(result.markdown, /- #1 \(issue\) · GitHub API HTTP 403/);
  assert.equal(result.warnings.length, 0, 'the entrypoint reports failures once, with setFailed');
});

test('should never write on a dry run', async (t) => {
  // given a writer that fails the test if called
  const writer: LabelWriter = {
    ensureLabel: async () => assert.fail('dry run created a label'),
    addLabel: async () => assert.fail('dry run added a label'),
  };
  const dryRunDeps: ApplyDeps = {
    ...deps(writer),
    issueStates: async (numbers) => new Map(numbers.map((number) => [number, { closed: true, stateReason: 'COMPLETED', comments: [] }])),
  };

  // when
  const result = await runApply({ inputDir: inputDir(t), dryRun: true, generateOutcome: 'success' }, dryRunDeps);

  // then
  assert.equal(result.written, undefined);
  assert.match(result.markdown, /Release-notes apply \(dry run\)/);
});

test('should refuse a real apply without a writer', async (t) => {
  await assert.rejects(runApply({ inputDir: inputDir(t), dryRun: false, generateOutcome: 'success' }, deps(undefined)), /needs a writer/);
});

test('should fail a real apply after a failed generate step instead of writing nothing quietly', async (t) => {
  await assert.rejects(runApply({ inputDir: inputDir(t), dryRun: false, generateOutcome: 'failure' }, deps(fakeWriter())), /outcome was failure/);
});

test('should fail a real apply on a missing labels.json', async (t) => {
  const directory = inputDir(t);
  rmSync(join(directory, 'labels.json'));

  await assert.rejects(runApply({ inputDir: directory, dryRun: false, generateOutcome: '' }, deps(fakeWriter())), /labels\.json not found/);
});

function writeResult(failed: WriteResult['failed']): WriteResult {
  return {
    schemaVersion: '1.0.0',
    version: VERSION,
    label: LABEL,
    labelCreated: false,
    applied: { issues: [], pullRequests: [] },
    alreadyLabelled: { issues: [], pullRequests: [] },
    failed,
    existingLabelsRead: true,
    throttling: { retries: 0, waitedSeconds: 0 },
    warnings: [],
  };
}

test('should link every failed item to its issue or pull request', () => {
  // given
  const result = writeResult([
    { target: 'issue', number: 1, error: 'GitHub API HTTP 403 adding version:8.10.14 to #1.' },
    { target: 'pull_request', number: 10, error: 'GitHub API HTTP 404 adding version:8.10.14 to #10.' },
  ]);

  // when
  const markdown = renderWriteReport(result, 'camunda/camunda');

  // then
  assert.match(markdown, /^- \[#1\]\(https:\/\/github\.com\/camunda\/camunda\/issues\/1\) \(issue\) · GitHub API HTTP 403/m);
  assert.match(markdown, /^- \[#10\]\(https:\/\/github\.com\/camunda\/camunda\/pull\/10\) \(pull request\) · GitHub API HTTP 404/m);
  assert.match(markdown, /A re-run labels only what is still missing\./);
});

test('should list failed items up to the cap and point at apply-result.json for the rest', () => {
  // given
  const failed = Array.from({ length: FAILED_LABEL_LIST_CAP + 5 }, (_, index) => ({ target: 'issue' as const, number: index + 1, error: 'HTTP 403' }));

  // when
  const markdown = renderWriteReport(writeResult(failed), 'camunda/camunda');

  // then
  assert.match(markdown, new RegExp(`Not labelled \\(${FAILED_LABEL_LIST_CAP + 5}\\)`));
  assert.equal(markdown.split('\n').filter((line) => line.startsWith('- [#')).length, FAILED_LABEL_LIST_CAP);
  assert.match(markdown, new RegExp(`\\[#${FAILED_LABEL_LIST_CAP}\\]`));
  assert.doesNotMatch(markdown, new RegExp(`\\[#${FAILED_LABEL_LIST_CAP + 1}\\]`));
  assert.match(markdown, /^- \+5 more, see apply-result\.json in the run artifacts$/m);
});

// --- the GitHub writer ---

const realFetch = globalThis.fetch;
afterEach(() => {
  globalThis.fetch = realFetch;
});

interface Call {
  readonly url: string;
  readonly method: string;
  readonly body?: unknown;
}

/** Answers each request with the next queued response and records it. */
function stubFetch(responses: readonly Response[]): Call[] {
  const calls: Call[] = [];
  const queue = [...responses];
  globalThis.fetch = (async (url: string, init?: RequestInit) => {
    calls.push({ url, method: init?.method ?? 'GET', body: init?.body ? JSON.parse(String(init.body)) : undefined });
    const next = queue.shift();
    if (!next) throw new Error(`unexpected request ${url}`);
    return next;
  }) as typeof fetch;
  return calls;
}

const noSleep = async () => {};

test('should create a missing label with the version-label colour', async () => {
  // given
  const calls = stubFetch([new Response('{}', { status: 404 }), new Response('{}', { status: 201 })]);

  // when
  const created = await githubLabelWriter('token', 'camunda', 'camunda', noSleep).ensureLabel(LABEL);

  // then
  assert.equal(created, true);
  assert.equal(new URL(calls[0]!.url).pathname, '/repos/camunda/camunda/labels/version%3A8.10.14');
  assert.deepEqual(calls[1], { url: 'https://api.github.com/repos/camunda/camunda/labels', method: 'POST', body: { name: LABEL, color: VERSION_LABEL_COLOR } });
});

test('should not create a label that exists', async () => {
  // given the label exists
  const calls = stubFetch([new Response('{}', { status: 200 })]);

  const created = await githubLabelWriter('token', 'camunda', 'camunda', noSleep).ensureLabel(LABEL);

  assert.equal(created, false);
  assert.equal(calls.length, 1);
});

test('should treat "already exists" on create as an existing label', async () => {
  // given a lookup that misses and a create that races with another one
  stubFetch([new Response('{}', { status: 404 }), new Response('{"message":"Validation Failed"}', { status: 422 })]);

  assert.equal(await githubLabelWriter('token', 'camunda', 'camunda', noSleep).ensureLabel(LABEL), false);
});

test('should add a label through the issues endpoint, which serves pull requests too', async () => {
  // given
  const response = new Response('[]', { status: 200 });
  const calls = stubFetch([response]);

  // when
  await githubLabelWriter('token', 'camunda', 'camunda', noSleep).addLabel(42, LABEL);

  // then
  assert.deepEqual(calls, [{ url: 'https://api.github.com/repos/camunda/camunda/issues/42/labels', method: 'POST', body: { labels: [LABEL] } }]);
  assert.equal(response.bodyUsed, true, 'the unread body is released so the connection can be reused');
});

test('should wait out a secondary rate limit for as long as GitHub asks, then retry', async () => {
  // given
  const calls = stubFetch([
    new Response('You have exceeded a secondary rate limit', { status: 403, headers: { 'retry-after': '7' } }),
    new Response('[]', { status: 200 }),
  ]);
  const waits: number[] = [];

  // when
  await githubLabelWriter('token', 'camunda', 'camunda', async (ms) => {
    waits.push(ms);
  }).addLabel(42, LABEL);

  // then
  assert.equal(calls.length, 2);
  assert.deepEqual(waits, [7000]);
});

test('should not follow a redirect on add, and report it as a failure', async () => {
  // given a transferred issue: GitHub answers the POST with a redirect
  const inits: RequestInit[] = [];
  globalThis.fetch = (async (_url: string, init?: RequestInit) => {
    inits.push(init ?? {});
    return new Response(null, { status: 301, headers: { location: 'https://api.github.com/repositories/1/issues/7' } });
  }) as typeof fetch;

  // when / then
  await assert.rejects(
    githubLabelWriter('token', 'camunda', 'camunda', noSleep).addLabel(42, LABEL),
    /HTTP 301 \(redirect, not followed; the item may have been transferred\) adding version:8\.10\.14 to #42/,
  );
  assert.equal(inits.length, 1);
  assert.equal(inits[0]!.redirect, 'manual', 'a followed redirect would turn the POST into a GET');
});

test('should report throttling in the summary when writes were retried', async (t) => {
  // given a writer that had to wait out GitHub
  const writer: LabelWriter = { ...fakeWriter(), stats: () => ({ retries: 2, waitedMs: 61_000 }) };

  // when
  const result = await runApply({ inputDir: inputDir(t), dryRun: false, generateOutcome: 'success' }, deps(writer));

  // then
  assert.deepEqual(result.written?.throttling, { retries: 2, waitedSeconds: 61 });
  assert.match(result.markdown, /2 retries after rate limits or transient errors, with 61 s of waiting in total\./);
});

test('should space label writes a second apart', async () => {
  // given a clock that does not move, so every gap is the full interval
  stubFetch([new Response('[]', { status: 200 }), new Response('[]', { status: 200 }), new Response('[]', { status: 200 })]);
  const waits: number[] = [];
  const writer = githubLabelWriter('token', 'camunda', 'camunda', async (ms) => void waits.push(ms), () => 0);

  // when
  for (const number of [1, 2, 3]) await writer.addLabel(number, LABEL);

  // then the first write goes at once, each later one waits
  assert.deepEqual(waits, [WRITE_INTERVAL_MS, WRITE_INTERVAL_MS]);
  assert.deepEqual(writer.stats?.(), { retries: 0, waitedMs: 0 }, 'pacing is not a retry');
});

test('should wait at least a minute after a secondary rate limit without retry-after on a write, but not on a read', async () => {
  // given the same unnamed secondary rate limit on a write and on a read
  const limited = () => new Response('You have exceeded a secondary rate limit', { status: 403 });
  stubFetch([limited(), new Response('[]', { status: 200 })]);
  const writeWaits: number[] = [];

  // when
  const writer = githubLabelWriter('token', 'camunda', 'camunda', async (ms) => void writeWaits.push(ms));
  await writer.addLabel(42, LABEL);
  stubFetch([limited(), new Response('[]', { status: 200 })]);
  const readWaits: number[] = [];
  await fetchWithRetry('https://api.github.com/repos/camunda/camunda/issues', {}, async (ms) => void readWaits.push(ms));

  // then
  assert.deepEqual(writeWaits, [WRITE_RATE_LIMIT_MIN_WAIT_MS]);
  assert.deepEqual(writer.stats?.(), { retries: 1, waitedMs: WRITE_RATE_LIMIT_MIN_WAIT_MS });
  assert.deepEqual(readWaits, [1000], 'reads keep the plain backoff');
});

test('should stop waiting once the retry budget is spent and fail the remaining writes at once', async () => {
  // given GitHub throttles every write with no retry-after
  let calls = 0;
  globalThis.fetch = (async () => {
    calls++;
    return new Response('rate limited', { status: 429 });
  }) as typeof fetch;
  const writer = githubLabelWriter('token', 'camunda', 'camunda', noSleep, () => 0);
  const outcomes: string[] = [];

  // when
  for (const number of [1, 2, 3, 4]) {
    await writer.addLabel(number, LABEL).then(
      () => outcomes.push('ok'),
      (error: Error) => outcomes.push(error.message),
    );
  }

  // then two writes use up the 8 minutes (4 retries of a minute each), the third is
  // refused at its first wait, and the fourth sends no request at all
  assert.equal(calls, 5 + 5 + 1);
  assert.match(outcomes[0]!, /kept returning HTTP 429/);
  assert.match(outcomes[1]!, /kept returning HTTP 429/);
  assert.match(outcomes[2]!, /Not attempted: GitHub asked to wait 60 s more after 480 s already waited on rate limits and transient errors, past the 8-minute wait budget\./);
  assert.match(outcomes[3]!, /Not attempted: the 8-minute wait budget for rate limits and transient errors is used up \(480 s waited\)\./);
  assert.equal(writer.stats?.().waitedMs, WRITE_WAIT_BUDGET_MS, 'never more than the budget');
});

test('should honour a long retry-after on a write in full instead of capping it', async () => {
  // given GitHub names a five-minute wait, past the 60 s cap reads use
  const calls = stubFetch([new Response('slow down', { status: 429, headers: { 'retry-after': '300' } }), new Response('[]', { status: 200 })]);
  const waits: number[] = [];

  // when
  await githubLabelWriter('token', 'camunda', 'camunda', async (ms) => void waits.push(ms)).addLabel(42, LABEL);

  // then
  assert.equal(calls.length, 2);
  assert.deepEqual(waits, [300_000]);
});

test('should not retry early when a named retry-after passes the wait budget, and attempt nothing more', async () => {
  // given GitHub names a wait longer than the whole budget
  const calls = stubFetch([new Response('slow down', { status: 429, headers: { 'retry-after': String(WRITE_WAIT_BUDGET_MS / 1000 + 1) } })]);
  const waits: number[] = [];
  const writer = githubLabelWriter('token', 'camunda', 'camunda', async (ms) => void waits.push(ms), () => 0);

  // when
  const first = await writer.addLabel(1, LABEL).then(() => 'ok', (error: Error) => error.message);
  const second = await writer.addLabel(2, LABEL).then(() => 'ok', (error: Error) => error.message);

  // then nothing was slept, nothing re-sent, and both items are reported
  assert.deepEqual(waits, []);
  assert.equal(calls.length, 1);
  assert.match(first, /Not attempted: GitHub asked to wait 481 s more after 0 s already waited/);
  assert.match(second, /Not attempted: the 8-minute wait budget .* is used up/);
});

test('should keep capping a long retry-after on a read', async () => {
  // given the same long retry-after on a plain read
  stubFetch([new Response('slow down', { status: 429, headers: { 'retry-after': '300' } }), new Response('[]', { status: 200 })]);
  const waits: number[] = [];

  // when
  await fetchWithRetry('https://api.github.com/repos/camunda/camunda/issues', {}, async (ms) => void waits.push(ms));

  // then
  assert.deepEqual(waits, [60_000]);
});

test('should surface a permission failure on add instead of retrying it', async () => {
  const calls = stubFetch([new Response('Resource not accessible by integration', { status: 403 })]);

  await assert.rejects(githubLabelWriter('token', 'camunda', 'camunda', noSleep).addLabel(42, LABEL), /HTTP 403 adding version:8\.10\.14 to #42/);
  assert.equal(calls.length, 1);
});
