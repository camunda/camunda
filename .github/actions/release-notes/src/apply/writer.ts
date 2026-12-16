import { fetchWithRetry, githubHeaders, repoApiUrl } from '../github';

/** The colour every existing `version:` label carries, so a label this action
 *  creates looks like the ones zcl created. */
export const VERSION_LABEL_COLOR = '8e8e8e';

/** GitHub's guidance for content-creating requests: about a second apart, and at
 *  least a minute after a secondary rate limit that names no `retry-after`. */
export const WRITE_INTERVAL_MS = 1_000;
export const WRITE_RATE_LIMIT_MIN_WAIT_MS = 60_000;
/** The most a writer waits before retries, in total. A wait that would pass it is
 *  refused: that item and every later write fail as "Not attempted", without a
 *  request, so a throttled run ends well inside the job's timeout and nothing is
 *  sent early while GitHub still limits us. */
export const WRITE_WAIT_BUDGET_MS = 8 * 60_000;

/** Retries (throttled or transient) and the time spent waiting before them. */
export interface WriteStats {
  readonly retries: number;
  readonly waitedMs: number;
}

/** The two writes a real apply makes. Issues and pull requests share the
 *  issues endpoint, so adding a label needs only the number. */
export interface LabelWriter {
  /** Creates the label when the repository lacks it. Returns whether it was created. */
  ensureLabel(label: string): Promise<boolean>;
  addLabel(number: number, label: string): Promise<void>;
  stats?(): WriteStats;
}

/** Retries (secondary rate limit, 429, 5xx) are `fetchWithRetry`'s, with the
 *  one-minute floor and the full named `retry-after` for writes, within the
 *  hard wait budget. Calls are made one at a time by the caller and
 *  paced a second apart here: the secondary rate limit fires on bursts of
 *  writes, and a patch labels tens of items, not thousands. */
export function githubLabelWriter(
  token: string,
  owner: string,
  repo: string,
  sleepImpl: (ms: number) => Promise<void> = (ms) => new Promise((resolve) => setTimeout(resolve, ms)),
  now: () => number = Date.now,
): LabelWriter {
  const base = repoApiUrl(owner, repo);
  let retries = 0;
  let waitedMs = 0;
  let exhausted = false;
  let lastWrite: number | undefined;
  const budget = `${WRITE_WAIT_BUDGET_MS / 60_000}-minute wait budget`;
  const backoff = async (ms: number): Promise<void> => {
    if (waitedMs + ms > WRITE_WAIT_BUDGET_MS) {
      exhausted = true;
      throw new Error(
        `Not attempted: GitHub asked to wait ${Math.round(ms / 1000)} s more after ${Math.round(waitedMs / 1000)} s already waited on rate limits and transient errors, past the ${budget}.`,
      );
    }
    retries++;
    waitedMs += ms;
    await sleepImpl(ms);
  };
  const write = async (url: string, body: object): Promise<Response> => {
    if (exhausted) {
      throw new Error(`Not attempted: the ${budget} for rate limits and transient errors is used up (${Math.round(waitedMs / 1000)} s waited).`);
    }
    if (lastWrite !== undefined) {
      const gap = WRITE_INTERVAL_MS - (now() - lastWrite);
      if (gap > 0) await sleepImpl(gap);
    }
    try {
      return await fetchWithRetry(
        url,
        // A followed redirect turns the POST into a GET that "succeeds" without writing.
        { method: 'POST', headers: githubHeaders(token, { json: true }), body: JSON.stringify(body), redirect: 'manual' },
        backoff,
        { minRateLimitWaitMs: WRITE_RATE_LIMIT_MIN_WAIT_MS, retryAfterCapMs: Number.POSITIVE_INFINITY },
      );
    } finally {
      lastWrite = now();
    }
  };
  return {
    stats: () => ({ retries, waitedMs }),
    async ensureLabel(label) {
      const existing = await fetchWithRetry(`${base}/labels/${encodeURIComponent(label)}`, { headers: githubHeaders(token) }, backoff);
      await release(existing);
      if (existing.ok) return false;
      if (existing.status !== 404) throw new Error(`GitHub API HTTP ${existing.status} reading label ${label}.`);
      const created = await write(`${base}/labels`, { name: label, color: VERSION_LABEL_COLOR });
      await release(created);
      if (created.ok) return true;
      // 422 is "already_exists": a concurrent run, or a retried create that had landed.
      if (created.status === 422) return false;
      throw new Error(`GitHub API HTTP ${created.status} creating label ${label}.`);
    },
    async addLabel(number, label) {
      const res = await write(`${base}/issues/${number}/labels`, { labels: [label] });
      await release(res);
      if (res.status >= 300 && res.status < 400) {
        throw new Error(`GitHub API HTTP ${res.status} (redirect, not followed; the item may have been transferred) adding ${label} to #${number}.`);
      }
      if (!res.ok) throw new Error(`GitHub API HTTP ${res.status} adding ${label} to #${number}.`);
    },
  };
}

/** None of these bodies is read; cancelling one frees its connection for the next write. */
async function release(res: Response): Promise<void> {
  try {
    await res.body?.cancel();
  } catch {
    // Already consumed or closed: nothing left to free.
  }
}
