import assert from 'node:assert/strict';
import { test } from 'node:test';
import { isOptOutTicked, OPT_OUT_PHRASE } from '../src/parser';
import { isBotAuthoredPull, OPT_OUT_LINE, type PullReview, type ReviewApi, REVIEW_BOT_LOGIN, REVIEW_MARKER, renderBlockingReview, renderResolvedReview, syncBlockingReview } from '../src/review';
import type { GateOutcome } from '../src/types';

const FAIL: GateOutcome = {
  outcome: 'fail',
  deliveryPath: 'direct',
  checks: [{ label: 'PR-issue link', outcome: 'fail', reasons: ['No linked issue found.', 'Add "closes #1234".'] }],
  link: { outcome: 'fail', code: 'unlinked-undeclared', reasons: ['No linked issue found.', 'Add "closes #1234".'] },
};
const PASS: GateOutcome = {
  outcome: 'pass',
  deliveryPath: 'direct',
  checks: [{ label: 'PR-issue link', outcome: 'pass', reasons: ['Linked to issue #1234.'] }],
  link: { outcome: 'pass', code: 'section-closing', reasons: ['Linked to issue #1234.'] },
};
const TITLE_FAIL: GateOutcome = {
  outcome: 'fail',
  deliveryPath: 'direct',
  checks: [{ label: 'PR title', outcome: 'fail', reasons: ['Bad title.'] }],
  link: PASS.link,
};

const ownReview = (overrides: Partial<PullReview> = {}): PullReview => ({
  id: 1,
  state: 'CHANGES_REQUESTED',
  body: `${REVIEW_MARKER}\nblocked`,
  authorLogin: REVIEW_BOT_LOGIN,
  ...overrides,
});

/** Records every call so a test can assert what the sync did. */
class FakeApi implements ReviewApi {
  readonly requested: string[] = [];
  readonly updated: { id: number; body: string }[] = [];
  readonly dismissed: number[] = [];
  /** Successful writes in order, e.g. `dismiss:7`, `update:7`. */
  readonly calls: string[] = [];
  constructor(
    private readonly reviews: PullReview[] = [],
    private readonly updateFails = false,
    private readonly requestFails = false,
    private readonly dismissFailsFor: number[] = [],
  ) {}
  async list(): Promise<PullReview[]> {
    return this.reviews;
  }
  async requestChanges(body: string): Promise<void> {
    if (this.requestFails) throw new Error('GitHub API 500 requesting changes');
    this.requested.push(body);
  }
  async update(id: number, body: string): Promise<void> {
    if (this.updateFails) throw new Error('GitHub API 422 updating review');
    this.updated.push({ id, body });
    this.calls.push(`update:${id}`);
  }
  async dismiss(id: number): Promise<void> {
    if (this.dismissFailsFor.includes(id)) throw new Error(`GitHub API 403 dismissing review ${id}`);
    this.dismissed.push(id);
    this.calls.push(`dismiss:${id}`);
  }
}

test('renderBlockingReview always carries the marker and the reasons', () => {
  const body = renderBlockingReview(FAIL);
  assert.ok(body.startsWith(REVIEW_MARKER));
  assert.ok(body.includes('No linked issue found.'));
});

test('unlinked-undeclared shows the expected section format with a non-numeric placeholder', () => {
  const body = renderBlockingReview(FAIL);
  assert.ok(body.includes('## Related issues\n\ncloses #<issue-number>'));
  assert.ok(body.includes('- [ ] This PR does not need a linked issue'));
  assert.ok(body.includes('tracked in another repository'));
});

test('the example opt-out line is what the parser matches once ticked', () => {
  assert.ok(isOptOutTicked(OPT_OUT_LINE.replace('[ ]', '[x]')));
  assert.ok(OPT_OUT_LINE.toLowerCase().includes(OPT_OUT_PHRASE));
});

test('pr-ref-in-section tells the author to link the issue, not the PR', () => {
  const link = { outcome: 'fail', code: 'pr-ref-in-section', reasons: ['Links a PR.'] } as const;
  const body = renderBlockingReview({ ...FAIL, link, checks: [{ label: 'PR-issue link', ...link }] });
  assert.ok(body.includes('Replace the PR number with the issue it tracks'));
  assert.ok(!body.includes('does not need a linked issue'));
});

test('a failed backport hop shows no section example', () => {
  const body = renderBlockingReview({ ...FAIL, deliveryPath: 'backportHop' });
  assert.ok(!body.includes('closes #<issue-number>'));
});

test('a title-only failure shows no link example', () => {
  const body = renderBlockingReview(TITLE_FAIL);
  assert.ok(body.includes('Bad title.'));
  assert.ok(!body.includes('closes #<issue-number>'));
});

test('requests changes with the reasons when the gate fails and no review is active', async () => {
  const api = new FakeApi();
  assert.equal(await syncBlockingReview(api, FAIL), 'requested');
  assert.equal(api.requested.length, 1);
  assert.ok(api.requested[0]?.startsWith(REVIEW_MARKER));
  assert.ok(api.requested[0]?.includes('No linked issue found.'));
});

test('is a noop when the active review already carries the current reasons', async () => {
  const api = new FakeApi([ownReview({ body: renderBlockingReview(FAIL) })]);
  assert.equal(await syncBlockingReview(api, FAIL), 'noop');
  assert.equal(api.requested.length, 0);
  assert.equal(api.updated.length, 0);
});

test('edits the active review in place when the reasons changed', async () => {
  const api = new FakeApi([ownReview({ id: 9, body: renderBlockingReview(FAIL) })]);
  assert.equal(await syncBlockingReview(api, TITLE_FAIL), 'updated');
  assert.deepEqual(api.updated.map((call) => call.id), [9]);
  assert.ok(api.updated[0]?.body.includes('Bad title.'));
  assert.equal(api.requested.length, 0);
  assert.equal(api.dismissed.length, 0);
});

test('dismisses and refiles when GitHub refuses the in-place edit', async () => {
  const api = new FakeApi([ownReview({ id: 9, body: renderBlockingReview(FAIL) })], true);
  assert.equal(await syncBlockingReview(api, TITLE_FAIL), 'refiled');
  assert.deepEqual(api.dismissed, [9]);
  assert.equal(api.requested.length, 1);
  assert.ok(api.requested[0]?.includes('Bad title.'));
});

test('keeps the old review blocking when the replacement cannot be filed', async () => {
  const api = new FakeApi([ownReview({ id: 9, body: renderBlockingReview(FAIL) })], true, true);
  await assert.rejects(syncBlockingReview(api, TITLE_FAIL));
  assert.deepEqual(api.dismissed, []);
});

test('keeps the newest review when a race left two active', async () => {
  const api = new FakeApi([ownReview({ id: 1, body: renderBlockingReview(FAIL) }), ownReview({ id: 2, body: renderBlockingReview(FAIL) })]);
  await syncBlockingReview(api, FAIL);
  assert.deepEqual(api.dismissed, [1]);
  assert.equal(api.requested.length, 0);
});

test('a refused dismissal of an extra review does not stop the kept review from being updated', async () => {
  const api = new FakeApi(
    [ownReview({ id: 1, body: renderBlockingReview(FAIL) }), ownReview({ id: 2, body: renderBlockingReview(FAIL) })],
    false,
    false,
    [1],
  );
  assert.equal(await syncBlockingReview(api, TITLE_FAIL), 'updated');
  assert.deepEqual(api.updated.map((call) => call.id), [2]);
});

test('reports a failed dismissal when refiling, after the replacement is already filed', async () => {
  const api = new FakeApi([ownReview({ id: 9, body: renderBlockingReview(FAIL) })], true, false, [9]);
  await assert.rejects(syncBlockingReview(api, TITLE_FAIL), /could not dismiss the superseded one/);
  assert.equal(api.requested.length, 1);
});

test('a refused dismissal on pass leaves that review untouched and still processes every review', async () => {
  const stale = renderBlockingReview(FAIL);
  const api = new FakeApi([ownReview({ id: 7, body: stale }), ownReview({ id: 8, body: stale })], false, false, [7]);
  await assert.rejects(syncBlockingReview(api, PASS), /could not dismiss 1 review/);
  assert.deepEqual(api.dismissed, [8]);
  assert.deepEqual(api.updated, [{ id: 8, body: renderResolvedReview() }]);
});

test('recognises PRs authored by the bot itself, which it cannot review', () => {
  assert.equal(isBotAuthoredPull(REVIEW_BOT_LOGIN), true);
  assert.equal(isBotAuthoredPull('some-engineer'), false);
  assert.equal(isBotAuthoredPull(undefined), false);
});

test('files a new review when the earlier one was dismissed', async () => {
  // Deliberate: a human dismissal lifts the block only until the next failing run.
  const api = new FakeApi([ownReview({ state: 'DISMISSED' })]);
  assert.equal(await syncBlockingReview(api, FAIL), 'requested');
});

test('dismisses the active bot review when the gate passes', async () => {
  const api = new FakeApi([ownReview({ id: 7 })]);
  assert.equal(await syncBlockingReview(api, PASS), 'dismissed');
  assert.deepEqual(api.dismissed, [7]);
});

test('rewrites the review as resolved after dismissing it, so no stale failure text stays readable', async () => {
  const api = new FakeApi([ownReview({ id: 7, body: renderBlockingReview(FAIL) })]);
  await syncBlockingReview(api, PASS);
  assert.deepEqual(api.calls, ['dismiss:7', 'update:7']);
  assert.deepEqual(api.updated, [{ id: 7, body: renderResolvedReview() }]);
  assert.ok(renderResolvedReview().startsWith(REVIEW_MARKER));
  assert.ok(renderResolvedReview().includes('passed'));
  assert.ok(!renderResolvedReview().includes('No linked issue'));
});

test('the dismissal stands when GitHub refuses the resolved-note edit', async () => {
  const api = new FakeApi([ownReview({ id: 7 })], true);
  assert.equal(await syncBlockingReview(api, PASS), 'dismissed');
  assert.deepEqual(api.dismissed, [7]);
  assert.equal(api.updated.length, 0);
});

test('does nothing for a PR that never failed — it stays review-free', async () => {
  const api = new FakeApi();
  assert.equal(await syncBlockingReview(api, PASS), 'noop');
  assert.equal(api.dismissed.length, 0);
});

test('never touches a review that carries the marker but was not filed by the bot', async () => {
  const api = new FakeApi([ownReview({ authorLogin: 'some-author' })]);
  assert.equal(await syncBlockingReview(api, PASS), 'noop');
  assert.equal(api.dismissed.length, 0);
});

test('never touches a human review without the marker', async () => {
  const api = new FakeApi([ownReview({ body: 'please rename this', authorLogin: 'reviewer' })]);
  assert.equal(await syncBlockingReview(api, PASS), 'noop');
  assert.equal(api.dismissed.length, 0);
});
