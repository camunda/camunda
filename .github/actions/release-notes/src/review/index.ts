import { githubHeaders, repoApiUrl } from '../github';
import { GATE_DOCS_URL } from '../comment';
import type { GateOutcome } from '../types';

/**
 * The blocking review the gate files while a PR cannot be attributed, so the
 * required-reviews rule keeps the merge button disabled without adding a
 * second required status check next to Unified CI's `check-results`.
 *
 * Same shape as the sticky comment: pure decide/sync logic on an injected
 * API, plus a plain-fetch adapter. The bot only ever sends REQUEST_CHANGES
 * and dismisses its own review — never APPROVE, because an approval could
 * count towards the human approval the rulesets require.
 */

/** Never change — how every future run finds the review it already filed. */
export const REVIEW_MARKER = '<!-- release-notes-pr-gate-review -->';

/** The identity GITHUB_TOKEN reviews are filed under. */
export const REVIEW_BOT_LOGIN = 'github-actions[bot]';

export interface PullReview {
  readonly id: number;
  readonly state: string;
  readonly body: string;
  readonly authorLogin: string | null;
}

export interface ReviewApi {
  list(): Promise<PullReview[]>;
  requestChanges(body: string): Promise<void>;
  dismiss(id: number, message: string): Promise<void>;
}

export type ReviewAction = 'requested' | 'dismissed' | 'noop';

const DISMISS_MESSAGE = 'Release-notes checks pass now.';

/** The reasons live in the sticky comment and the job summary; the review
 *  only has to say "blocked" and point at them. */
export function renderBlockingReview(): string {
  return `${REVIEW_MARKER}\nThis PR cannot be attributed in the release notes yet. The sticky comment names the reason and the fix; this review clears itself once the check passes.\n\n[Causes and fixes](${GATE_DOCS_URL})\n`;
}

function isOwnActiveReview(review: PullReview): boolean {
  return review.state === 'CHANGES_REQUESTED' && review.authorLogin === REVIEW_BOT_LOGIN && review.body.includes(REVIEW_MARKER);
}

/** fail: file one blocking review unless one is already active. pass:
 *  dismiss the bot's own active review(s); a PR that never failed gets nothing. */
export async function syncBlockingReview(api: ReviewApi, gate: GateOutcome): Promise<ReviewAction> {
  const active = (await api.list()).filter(isOwnActiveReview);

  if (gate.outcome === 'fail') {
    if (active.length > 0) return 'noop';
    await api.requestChanges(renderBlockingReview());
    return 'requested';
  }

  if (active.length === 0) return 'noop';
  for (const review of active) await api.dismiss(review.id, DISMISS_MESSAGE);
  return 'dismissed';
}

/** pull-request reviews API over plain fetch. Uses GITHUB_TOKEN with
 *  `pull-requests: write`; dismissing needs the actor on the ruleset's
 *  dismissal allowlist when "Restrict who can dismiss reviews" is on. */
export class GithubReviewApi implements ReviewApi {
  private readonly pullUrl: string;
  private readonly headers: Record<string, string>;

  constructor(
    token: string,
    owner: string,
    repo: string,
    private readonly prNumber: number,
  ) {
    this.pullUrl = `${repoApiUrl(owner, repo)}/pulls/${prNumber}`;
    this.headers = githubHeaders(token, { json: true });
  }

  async list(): Promise<PullReview[]> {
    const perPage = 100;
    const all: PullReview[] = [];
    for (let page = 1; ; page++) {
      const res = await fetch(`${this.pullUrl}/reviews?per_page=${perPage}&page=${page}`, { headers: this.headers });
      if (!res.ok) throw new Error(`GitHub API ${res.status} listing reviews on #${this.prNumber}`);
      const batch = (await res.json()) as { id: number; state: string; body: string | null; user: { login: string } | null }[];
      all.push(...batch.map((review) => ({ id: review.id, state: review.state, body: review.body ?? '', authorLogin: review.user?.login ?? null })));
      if (batch.length < perPage) break;
    }
    return all;
  }

  async requestChanges(body: string): Promise<void> {
    const res = await fetch(`${this.pullUrl}/reviews`, {
      method: 'POST',
      headers: this.headers,
      body: JSON.stringify({ event: 'REQUEST_CHANGES', body }),
    });
    if (!res.ok) throw new Error(`GitHub API ${res.status} requesting changes on #${this.prNumber}`);
  }

  async dismiss(id: number, message: string): Promise<void> {
    const res = await fetch(`${this.pullUrl}/reviews/${id}/dismissals`, {
      method: 'PUT',
      headers: this.headers,
      body: JSON.stringify({ message }),
    });
    if (!res.ok) throw new Error(`GitHub API ${res.status} dismissing review ${id} on #${this.prNumber}`);
  }
}
