import { fetchJsonWithRetry, fetchWithRetry, githubHeaders, repoApiUrl } from '../github';
import { SECTION_HEADING } from '../parser';
import type { GateOutcome, PolicyCode } from '../types';

/**
 * The blocking review the gate files while a PR cannot be attributed, so the
 * required-reviews rule keeps the merge button disabled without adding a
 * second required status check next to Unified CI's `check-results`. The
 * review body carries the failing reasons and the fix.
 *
 * Pure decide/sync logic on an injected API, plus a fetch adapter. The
 * bot only ever sends REQUEST_CHANGES and dismisses its own review — never
 * APPROVE, because an approval could count towards the human approval the
 * rulesets require.
 */

/** Never change — how every future run finds the review it already filed. */
export const REVIEW_MARKER = '<!-- release-notes-pr-gate-review -->';

/** The identity GITHUB_TOKEN reviews are filed under. */
export const REVIEW_BOT_LOGIN = 'github-actions[bot]';

/** Where the review sends authors for the full list of causes and fixes. */
export const GATE_DOCS_URL = 'https://camunda.github.io/camunda/ci/#release-notes-pr-gate';

/** The template's opt-out line. The parser matches OPT_OUT_PHRASE anywhere
 *  after the ticked box, so the label may extend it; a test pins that. */
export const OPT_OUT_LINE = '- [ ] This PR does not need a linked issue (no tracked issue, or it is tracked in another repository)';

export interface PullReview {
  readonly id: number;
  readonly state: string;
  readonly body: string;
  readonly authorLogin: string | null;
}

export interface ReviewApi {
  list(): Promise<PullReview[]>;
  requestChanges(body: string): Promise<void>;
  update(id: number, body: string): Promise<void>;
  dismiss(id: number, message: string): Promise<void>;
}

/** What syncBlockingReview did — surfaced to the job log, and asserted in tests. */
export type ReviewAction = 'requested' | 'updated' | 'refiled' | 'dismissed' | 'skipped' | 'noop';

const DISMISS_MESSAGE = 'Release-notes checks pass now.';
const SUPERSEDED_MESSAGE = 'Superseded by an updated review.';

/** What a failing link check should look like, shown only when that check
 *  fails. The placeholder is deliberately not a number: pasted unchanged it
 *  matches nothing, whereas `#1234` would link a real, unrelated issue. */
function linkExample(code: PolicyCode): string | null {
  if (code === 'pr-ref-in-section') {
    return 'Replace the PR number with the issue it tracks (a PR number is never accepted here):\n\n```md\n'
      + `## ${SECTION_HEADING}\n\ncloses #<issue-number>\n\`\`\`\n`;
  }
  if (code === 'unlinked-undeclared') {
    return `Expected format in the PR description:\n\n\`\`\`md\n## ${SECTION_HEADING}\n\ncloses #<issue-number>\n\n${OPT_OUT_LINE}\n\`\`\`\n\n`
      + '- `closes #<issue-number>` when this PR fully resolves the issue, or `relates to #<issue-number>` when it is one of several PRs for it.\n'
      + '- No tracked issue (hotfix, dep bump, CI/refactor)? Tick the checkbox instead.\n';
  }
  return null;
}

/** Deliberately terse: the reasons name the exact fix; everything else (why
 *  the rule exists, rollout state) lives behind GATE_DOCS_URL. */
export function renderBlockingReview(gate: GateOutcome): string {
  const blocks = gate.checks
    .filter((check) => check.outcome === 'fail')
    .map((check) => `**${check.label}**\n${check.reasons.map((reason) => `- ${reason}`).join('\n')}`)
    .join('\n\n');
  // A backport hop's reasons already speak to the marker; the section example would be noise.
  const example = gate.link.outcome === 'fail' && gate.deliveryPath === 'direct' ? linkExample(gate.link.code) : null;
  const footer = `[Causes and fixes](${GATE_DOCS_URL}) · this review clears itself once the check passes`;
  return `${REVIEW_MARKER}\n### ❌ Release-notes checks\n\n${blocks}\n\n${example ? `${example}\n` : ''}${footer}\n`;
}

/** What a review says once the check passes and it is dismissed: the failure
 *  text must not stay readable on a review that is collapsed but still in the
 *  timeline. */
export function renderResolvedReview(): string {
  return `${REVIEW_MARKER}\n### ✅ Release-notes checks passed\n\nThe issue is resolved; this review was dismissed automatically.\n`;
}

/** GitHub refuses a review from the PR's own author (422), and the bot is the
 *  author of PRs that workflows open with the plain GITHUB_TOKEN. */
export function isBotAuthoredPull(authorLogin: string | null | undefined): boolean {
  return authorLogin === REVIEW_BOT_LOGIN;
}

function isOwnActiveReview(review: PullReview): boolean {
  return review.state === 'CHANGES_REQUESTED' && review.authorLogin === REVIEW_BOT_LOGIN && review.body.includes(REVIEW_MARKER);
}

const errorText = (err: unknown): string => (err instanceof Error ? err.message : String(err));

/** fail: keep exactly one active review carrying the current reasons — file
 *  it, edit it in place, or (if GitHub refuses the edit) file a replacement and
 *  then dismiss the old one. The newest active review is the one kept.
 *  pass: dismiss the bot's own active review(s), then mark each dismissed one
 *  resolved; a PR that never failed gets nothing. A review whose dismissal
 *  fails is left untouched — it still blocks, so it keeps its failure text —
 *  and is reported after every review has been tried.
 *  Only CHANGES_REQUESTED reviews count as active, so a review dismissed by
 *  hand is replaced on the next failing run: dismissal is never a permanent
 *  bypass. */
export async function syncBlockingReview(api: ReviewApi, gate: GateOutcome): Promise<ReviewAction> {
  const active = (await api.list()).filter(isOwnActiveReview);

  if (gate.outcome === 'pass') {
    if (active.length === 0) return 'noop';
    const failures: string[] = [];
    for (const review of active) {
      try {
        await api.dismiss(review.id, DISMISS_MESSAGE);
      } catch (err) {
        failures.push(errorText(err));
        continue;
      }
      // GitHub accepts a body edit on a dismissed review. Best-effort: the
      // block is already lifted, a stale note is only cosmetic.
      await api.update(review.id, renderResolvedReview()).catch(() => undefined);
    }
    if (failures.length > 0) throw new Error(`could not dismiss ${failures.length} review(s): ${failures.join('; ')}`);
    return 'dismissed';
  }

  const body = renderBlockingReview(gate);
  const current = active[active.length - 1];
  if (!current) {
    await api.requestChanges(body);
    return 'requested';
  }

  // Two runs racing can leave two active reviews; keep the newest. A refused
  // dismissal of an extra must not stop the kept review from being updated.
  const extras = active.slice(0, -1);
  for (const extra of extras) await api.dismiss(extra.id, SUPERSEDED_MESSAGE).catch(() => undefined);
  if (current.body.trim() === body.trim()) return extras.length > 0 ? 'updated' : 'noop';

  try {
    await api.update(current.id, body);
    return 'updated';
  } catch {
    // File the replacement first: if it fails, the old review keeps blocking.
    await api.requestChanges(body);
    try {
      await api.dismiss(current.id, SUPERSEDED_MESSAGE);
    } catch (err) {
      // The replacement is the newest, so the next run keeps it and retries this dismissal.
      throw new Error(`filed the replacement review but could not dismiss the superseded one: ${errorText(err)}`);
    }
    return 'refiled';
  }
}

/** pull-request reviews API over `fetchWithRetry` (backoff on throttles and
 *  5xx; a 422 returns at once, which the refile fallback relies on). Uses
 *  GITHUB_TOKEN with `pull-requests: write`; dismissing needs the actor on the
 *  ruleset's dismissal allowlist when "Restrict who can dismiss reviews" is on. */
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
      const res = await fetchJsonWithRetry<{ id: number; state: string; body: string | null; user: { login: string } | null }[]>(
        `${this.pullUrl}/reviews?per_page=${perPage}&page=${page}`,
        { headers: this.headers },
      );
      if (!res.ok) throw new Error(`GitHub API ${res.status} listing reviews on #${this.prNumber}`);
      const batch = res.data;
      all.push(...batch.map((review) => ({ id: review.id, state: review.state, body: review.body ?? '', authorLogin: review.user?.login ?? null })));
      if (batch.length < perPage) break;
    }
    return all;
  }

  async requestChanges(body: string): Promise<void> {
    // A retried POST may file a duplicate if the first one landed; the next
    // sync keeps the newest active review and dismisses the extra.
    const res = await fetchWithRetry(`${this.pullUrl}/reviews`, {
      method: 'POST',
      headers: this.headers,
      body: JSON.stringify({ event: 'REQUEST_CHANGES', body }),
    });
    if (!res.ok) throw new Error(`GitHub API ${res.status} requesting changes on #${this.prNumber}`);
  }

  async update(id: number, body: string): Promise<void> {
    const res = await fetchWithRetry(`${this.pullUrl}/reviews/${id}`, {
      method: 'PUT',
      headers: this.headers,
      body: JSON.stringify({ body }),
    });
    if (!res.ok) throw new Error(`GitHub API ${res.status} updating review ${id} on #${this.prNumber}`);
  }

  async dismiss(id: number, message: string): Promise<void> {
    const res = await fetchWithRetry(`${this.pullUrl}/reviews/${id}/dismissals`, {
      method: 'PUT',
      headers: this.headers,
      body: JSON.stringify({ message }),
    });
    if (!res.ok) throw new Error(`GitHub API ${res.status} dismissing review ${id} on #${this.prNumber}`);
  }
}
