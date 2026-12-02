import assert from 'node:assert/strict';
import { test } from 'node:test';
import { type PullReview, type ReviewApi, REVIEW_BOT_LOGIN, REVIEW_MARKER, syncBlockingReview } from '../src/review';
import type { GateOutcome } from '../src/types';

const FAIL: GateOutcome = {
  outcome: 'fail',
  deliveryPath: 'direct',
  checks: [{ label: 'PR-issue link', outcome: 'fail', reasons: ['No linked issue found.'] }],
  link: { outcome: 'fail', code: 'unlinked-undeclared', reasons: ['No linked issue found.'] },
};
const PASS: GateOutcome = {
  outcome: 'pass',
  deliveryPath: 'direct',
  checks: [{ label: 'PR-issue link', outcome: 'pass', reasons: ['Linked to issue #1234.'] }],
  link: { outcome: 'pass', code: 'section-closing', reasons: ['Linked to issue #1234.'] },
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
  readonly dismissed: number[] = [];
  constructor(private readonly reviews: PullReview[] = []) {}
  async list(): Promise<PullReview[]> {
    return this.reviews;
  }
  async requestChanges(body: string): Promise<void> {
    this.requested.push(body);
  }
  async dismiss(id: number): Promise<void> {
    this.dismissed.push(id);
  }
}

test('requests changes once when the gate fails and no review is active', async () => {
  const api = new FakeApi();
  assert.equal(await syncBlockingReview(api, FAIL), 'requested');
  assert.equal(api.requested.length, 1);
  assert.ok(api.requested[0]?.includes(REVIEW_MARKER));
});

test('is a noop when the gate fails and the bot review is already active', async () => {
  const api = new FakeApi([ownReview()]);
  assert.equal(await syncBlockingReview(api, FAIL), 'noop');
  assert.equal(api.requested.length, 0);
});

test('files a new review when the earlier one was dismissed', async () => {
  const api = new FakeApi([ownReview({ state: 'DISMISSED' })]);
  assert.equal(await syncBlockingReview(api, FAIL), 'requested');
});

test('dismisses the active bot review when the gate passes', async () => {
  const api = new FakeApi([ownReview({ id: 7 })]);
  assert.equal(await syncBlockingReview(api, PASS), 'dismissed');
  assert.deepEqual(api.dismissed, [7]);
});

test('does nothing for a PR that never failed', async () => {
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
