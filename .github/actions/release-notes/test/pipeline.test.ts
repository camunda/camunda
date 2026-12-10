import assert from 'node:assert/strict';
import { test } from 'node:test';
import { processPr } from '../src/pipeline';
import type { PipelinePrInput, PipelineResolver } from '../src/pipeline';
import type { ParsedRef, ResolvedRef } from '../src/types';

/** A fake resolver: classifies every ref number 100 as a live issue, 999 as missing. */
function fakeResolver(
  originals: Record<number, { body: string; title: string; authorLogin?: string; mergedAt?: string }> = {},
  issueTitles: Record<number, string> = {},
  counts: { originalPulls: number; resolveCalls: number } = { originalPulls: 0, resolveCalls: 0 },
): PipelineResolver {
  return {
    async resolveRefs(refs: readonly ParsedRef[]): Promise<ResolvedRef[]> {
      counts.resolveCalls++;
      return refs.map((ref) => ({ ...ref, target: ref.number === 999 ? 'missing' : 'issue', crossRepo: false }));
    },
    async fetchOriginalPull(number: number, repo: string | null) {
      counts.originalPulls++;
      // Mirrors GithubResolver.fetchOriginalPull: a cross-repo marker never
      // resolves to a same-numbered PR in this repo.
      if (repo !== null) return null;
      return originals[number] ?? null;
    },
    async fetchIssueTitle(number: number) {
      return issueTitles[number] ?? null;
    },
  };
}

function prInput(overrides: Partial<PipelinePrInput> = {}): PipelinePrInput {
  return {
    number: 1,
    title: 'feat: add batch delete API',
    body: '## Related issues\ncloses #100',
    mergedAt: '2026-08-01T00:00:00Z',
    labels: [],
    closingIssuesReferences: [],
    ...overrides,
  };
}

test('a plain direct PR attributes via its section and categorizes by its own title', async () => {
  const out = await processPr(fakeResolver(), prInput(), { gateRequiredAt: null });
  assert.equal(out.attribution.source, 'section');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
  assert.equal(out.categorization.section, 'Features');
});

test('an attributed PR displays the ISSUE title, not the PR title — the issue is written for a release-notes reader', async () => {
  const out = await processPr(
    fakeResolver({}, { 100: 'Batch delete silently drops rows over 500' }),
    prInput({ title: 'feat: add batch delete API' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.title, 'Batch delete silently drops rows over 500');
});


test('a renovate dependency-update PR shows "name: old -> new", never its own title or the issue title', async () => {
  const body = [
    '| Package | Change |',
    '|---|---|',
    '| [org.liquibase:liquibase-core](https://x) | `5.0.3` → `5.0.4` |',
  ].join('\n');
  const out = await processPr(
    fakeResolver({}, { 100: 'should never be shown for a deps PR' }),
    prInput({
      title: 'deps: Update dependency org.liquibase:liquibase-core to v5.0.4 (stable/8.9)',
      body,
      authorLogin: 'renovate[bot]',
    }),
    { gateRequiredAt: null },
  );
  assert.equal(out.title, 'org.liquibase:liquibase-core: 5.0.3 → 5.0.4');
});

test('a human-opened backport keeps [Backport ...] out of its displayed title', async () => {
  const out = await processPr(
    fakeResolver(),
    prInput({ title: '[Backport stable/8.8] fix: correct retry backoff', body: '## Related issues\ncloses #100' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.title, 'fix: correct retry backoff');
});

test('an inherit-original bot backport displays the ORIGINAL title, not its own placeholder', async () => {
  const resolver = fakeResolver({
    200: { body: '## Related issues\ncloses #100', title: '[Backport stable/8.8] fix: correct retry backoff' },
  });
  const out = await processPr(
    resolver,
    prInput({
      number: 300,
      title: 'chore stuff', // the bot's own title doesn't parse — inherit-original must rescue display too
      body: 'Backport of #200',
      authorLogin: 'monorepo-devops-automation[bot]',
    }),
    { gateRequiredAt: null },
  );
  assert.equal(out.title, 'fix: correct retry backoff');
});

test('a backported Renovate original categorizes as Dependency updates via its OWN author, not the automation bot\'s', async () => {
  // given — the automation bot has no `deps` override; only renovate does
  const body = [
    '| Package | Change |',
    '|---|---|',
    '| [org.liquibase:liquibase-core](https://x) | `5.0.3` → `5.0.4` |',
  ].join('\n');
  const resolver = fakeResolver({
    200: { body, title: 'deps: Update dependency org.liquibase:liquibase-core to v5.0.4 (stable/8.9)', authorLogin: 'renovate[bot]' },
  });

  // when
  const out = await processPr(
    resolver,
    prInput({ number: 300, title: 'chore stuff', body: 'Backport of #200', authorLogin: 'monorepo-devops-automation[bot]' }),
    { gateRequiredAt: null },
  );

  // then
  assert.equal(out.categorization.section, 'Dependency updates');
  assert.equal(out.title, 'org.liquibase:liquibase-core: 5.0.3 → 5.0.4');
  assert.deepEqual(out.dependencies, [{ name: 'org.liquibase:liquibase-core', from: '5.0.3', to: '5.0.4' }]);
});

test('a PR with no linked issue and no backport marker stays unattributed and keeps its own title', async () => {
  const out = await processPr(fakeResolver(), prInput({ body: 'no refs here' }), { gateRequiredAt: null });
  assert.equal(out.attribution.source, 'unattributed');
  assert.equal(out.title, 'feat: add batch delete API');
});

test('a backport bot PR with only a marker hops to the original and inherits its section attribution + type', async () => {
  const resolver = fakeResolver({
    200: { body: '## Related issues\ncloses #100', title: 'fix: correct retry backoff' },
  });
  const out = await processPr(
    resolver,
    prInput({
      number: 300,
      title: '[Backport 8.8] chore stuff',
      body: 'Backport of #200',
      authorLogin: 'monorepo-devops-automation[bot]',
    }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'section');
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
  assert.equal(out.categorization.section, 'Bug Fixes');
});

test('a backport whose injected refs RESOLVE still defers to the original — the bot copied the template placeholder in', async () => {
  // The real 8.9.19 defect. backport-action fills `relates to ${issue_refs}`
  // from the original's body without stripping HTML comments, so the PR
  // template's own `<!-- closes #1234 -->` examples arrive as visible refs —
  // four of them, ahead of the real one. A body-wide scan succeeds on those, so
  // gating the hop on failure left #1234 (a 2018 issue) describing the fix.
  const resolver = fakeResolver(
    { 200: { body: '## Related issues\ncloses #100', title: 'fix: distinguish restarted members' } },
    { 100: 'Members restarting are treated as long-lived', 1234: 'MessageCorrelationTest is unstable' },
  );
  const out = await processPr(
    resolver,
    prInput({
      number: 300,
      title: '[Backport stable/8.9] fix: distinguish restarted members',
      body: 'Backport of #200\n\nrelates to #1234 #1234 #1234 #1234 #100',
      authorLogin: 'monorepo-devops-automation[bot]',
    }),
    { gateRequiredAt: null },
  );

  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
  assert.ok(!out.attribution.issueNumbers.includes(1234));
  // and the customer-facing title comes from the real issue, not the placeholder
  assert.equal(out.title, 'Members restarting are treated as long-lived');
});

test('the hop is not escapable by giving the injected refs a Related issues heading', async () => {
  // Guards the fix against its own fragility: keying the hop on which parse
  // path fired would break the moment backport-action's description template
  // gained a section heading, silently restoring the placeholder attribution.
  const resolver = fakeResolver(
    { 200: { body: '## Related issues\ncloses #100', title: 'fix: real work' } },
    { 100: 'The real issue', 1234: 'MessageCorrelationTest is unstable' },
  );
  const out = await processPr(
    resolver,
    prInput({
      number: 300,
      title: '[Backport stable/8.9] fix: real work',
      body: 'Backport of #200\n\n## Related issues\nrelates to #1234',
      authorLogin: 'monorepo-devops-automation[bot]',
    }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
});

test('an opt-out ticked on the backport itself outranks the original — it is a statement, not a copied ref', async () => {
  const resolver = fakeResolver({ 200: { body: '## Related issues\ncloses #100', title: 'fix: real work' } });
  const out = await processPr(
    resolver,
    prInput({
      number: 300,
      title: '[Backport stable/8.9] fix: real work',
      // The tick counts only inside the section, which is where the template
      // puts it — a stray checkbox elsewhere in a body is not a declaration.
      body: 'Backport of #200\n\n## Related issues\n\n- [x] This PR does not need a linked issue',
      authorLogin: 'monorepo-devops-automation[bot]',
    }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'optOut');
  assert.equal(out.attribution.deliveryPath, 'direct');
  assert.deepEqual(out.attribution.issueNumbers, []);
});

test('renovate[bot] with no linked issue is exempt, not unattributed — mirrors the gate\'s BOT_LINK_EXEMPT', async () => {
  const out = await processPr(
    fakeResolver(),
    prInput({ number: 500, title: 'deps: bump foo to 1.2.3', body: 'Bumps foo from 1.2.2 to 1.2.3.', authorLogin: 'renovate[bot]' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'botExempt');
});

test('an exempt bot author with a REAL linked issue keeps that real attribution, exemption never overrides an actual link', async () => {
  const out = await processPr(
    fakeResolver(),
    prInput({ number: 501, title: 'deps: bump foo', body: '## Related issues\ncloses #100', authorLogin: 'renovate[bot]' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'section');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
});

test('a non-exempt author with no linked issue still lands in the unattributed bucket', async () => {
  const out = await processPr(
    fakeResolver(),
    prInput({ number: 502, title: 'ci: bump runner', body: 'no refs here', authorLogin: 'dependabot[bot]' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'unattributed');
});

// Dependency-bot bodies embed the upstream changelog, whose "Fixes #N" point
// at the upstream repo — a legacy scan would attribute unrelated issues here.
const UPSTREAM_CHANGELOG_BODY = 'Bumps foo from 1.2.2 to 1.2.3.\n\n### Release notes\n- Fixes #100 crash on startup';

test('a dependency-bot PR never falls back to the legacy body scan — its keyworded refs belong to the upstream changelog', async () => {
  const counts = { originalPulls: 0, resolveCalls: 0 };
  const out = await processPr(
    fakeResolver({}, {}, counts),
    prInput({ number: 503, title: 'deps: bump foo to 1.2.3', body: UPSTREAM_CHANGELOG_BODY, authorLogin: 'renovate[bot]' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'botExempt');
  assert.deepEqual(out.attribution.issueNumbers, []);
  assert.equal(counts.resolveCalls, 0);
});

test('a dependabot PR skips the legacy body scan too, landing unattributed rather than on an upstream issue', async () => {
  const out = await processPr(
    fakeResolver(),
    prInput({ number: 504, title: 'deps: bump foo to 1.2.3', body: UPSTREAM_CHANGELOG_BODY, authorLogin: 'dependabot[bot]' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'unattributed');
});

test('a backport of a dependency-bot original skips the legacy scan of the ORIGINAL body', async () => {
  const out = await processPr(
    fakeResolver({ 200: { body: UPSTREAM_CHANGELOG_BODY, title: 'deps: bump foo to 1.2.3', authorLogin: 'renovate[bot]' } }),
    prInput({ number: 505, title: '[Backport 8.8] deps: bump foo', body: 'Backport of #200', authorLogin: 'monorepo-devops-automation[bot]' }),
    { gateRequiredAt: null },
  );
  assert.deepEqual(out.attribution.issueNumbers, []);
  assert.notEqual(out.attribution.source, 'legacyBodyScan');
});

test('a post-gate PR that falls back to the legacy scan is flagged as an anomaly', async () => {
  const out = await processPr(
    fakeResolver(),
    prInput({ body: 'no section but the prose says fixes #100' }),
    { gateRequiredAt: '2026-07-01T00:00:00Z' },
  );
  assert.equal(out.attribution.source, 'legacyBodyScan');
  assert.equal(out.anomaly, 'post_gate_fallback_attribution');
});

test('the backport hop and the inherit-original title share ONE fetch of the original PR', async () => {
  const counts = { originalPulls: 0, resolveCalls: 0 };
  const resolver = fakeResolver(
    { 200: { body: '## Related issues\ncloses #100', title: 'fix: correct retry backoff' } },
    {},
    counts,
  );
  const out = await processPr(
    resolver,
    prInput({ number: 300, title: 'chore stuff', body: 'Backport of #200', authorLogin: 'monorepo-devops-automation[bot]' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.equal(out.title, 'fix: correct retry backoff');
  assert.equal(counts.originalPulls, 1, 'attribution and title resolution must reuse the same lookup');
});

test('a PR with no backport marker never fetches an original PR at all', async () => {
  const counts = { originalPulls: 0, resolveCalls: 0 };
  const out = await processPr(fakeResolver({}, {}, counts), prInput({ body: 'no refs here' }), { gateRequiredAt: null });
  assert.equal(out.attribution.source, 'unattributed');
  assert.equal(counts.originalPulls, 0);
});

test('a post-gate backport of a PRE-gate original is not an anomaly — the rule keys on the original\'s merge', async () => {
  const resolver = fakeResolver({ 200: { body: 'fixes #100', title: 'fix: correct retry backoff', mergedAt: '2026-06-01T00:00:00Z' } });
  const out = await processPr(
    resolver,
    prInput({ number: 300, body: 'Backport of #200', mergedAt: '2026-08-01T00:00:00Z' }),
    { gateRequiredAt: '2026-07-01T00:00:00Z' },
  );
  assert.equal(out.attribution.source, 'legacyBodyScan');
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.equal(out.anomaly, undefined);
});

test('a post-gate backport of a POST-gate original still flags the anomaly', async () => {
  const resolver = fakeResolver({ 200: { body: 'fixes #100', title: 'fix: correct retry backoff', mergedAt: '2026-07-15T00:00:00Z' } });
  const out = await processPr(
    resolver,
    prInput({ number: 301, body: 'Backport of #200', mergedAt: '2026-08-01T00:00:00Z' }),
    { gateRequiredAt: '2026-07-01T00:00:00Z' },
  );
  assert.equal(out.anomaly, 'post_gate_fallback_attribution');
});

test('an original with no merge timestamp falls back to the backport\'s own, never skipping the check', async () => {
  const resolver = fakeResolver({ 200: { body: 'fixes #100', title: 'fix: correct retry backoff' } });
  const out = await processPr(
    resolver,
    prInput({ number: 302, body: 'Backport of #200', mergedAt: '2026-08-01T00:00:00Z' }),
    { gateRequiredAt: '2026-07-01T00:00:00Z' },
  );
  assert.equal(out.anomaly, 'post_gate_fallback_attribution');
});

test('a section-attributed PR never resolves the body-wide legacy scan — its refs would be resolved twice', async () => {
  const counts = { originalPulls: 0, resolveCalls: 0 };
  const out = await processPr(fakeResolver({}, {}, counts), prInput(), { gateRequiredAt: null });
  assert.equal(out.attribution.source, 'section');
  assert.equal(counts.resolveCalls, 1, 'only the section scan should reach the resolver');
});

test('a natively-attributed PR (no section) never resolves the legacy scan either', async () => {
  const counts = { originalPulls: 0, resolveCalls: 0 };
  const out = await processPr(
    fakeResolver({}, {}, counts),
    prInput({ body: 'no refs in the body at all', closingIssuesReferences: [100] }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'closingIssuesReferences');
  assert.equal(counts.resolveCalls, 0);
});

test('an opt-out PR never resolves the legacy scan', async () => {
  const counts = { originalPulls: 0, resolveCalls: 0 };
  const out = await processPr(
    fakeResolver({}, {}, counts),
    prInput({ body: '## Related issues\n- [x] This PR does not need a linked issue\n\nsee also #100' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'optOut');
  assert.equal(counts.resolveCalls, 1, 'the section is still scanned, the body is not');
});

test('a PR whose only ref is outside the section still reaches the legacy scan', async () => {
  const counts = { originalPulls: 0, resolveCalls: 0 };
  const out = await processPr(
    fakeResolver({}, {}, counts),
    prInput({ body: 'the prose says fixes #100' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'legacyBodyScan');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
});

test('a bare mention with no keyword is not attribution, even in the legacy scan', async () => {
  // given — an incidental "similar to #100", not a real closing/relates link
  const out = await processPr(fakeResolver(), prInput({ body: 'this looks similar to #100' }), { gateRequiredAt: null });

  // then
  assert.equal(out.attribution.source, 'unattributed');
});

test('the legacy scan still finds a keyworded ref alongside a bare mention', async () => {
  // given
  const out = await processPr(
    fakeResolver(),
    prInput({ body: 'fixes #100, also see #999 for related discussion' }),
    { gateRequiredAt: null },
  );

  // then — #999 is a bare mention (filtered before resolving) and would also
  // resolve to "missing" if it weren't, so this pins both guards at once
  assert.equal(out.attribution.source, 'legacyBodyScan');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
});

test('a cross-repo backport marker never inherits a same-numbered PR from this repo', async () => {
  const resolver = fakeResolver({
    // Same number as the cross-repo marker below — must NOT be picked up.
    200: { body: '## Related issues\ncloses #100', title: 'fix: unrelated local PR' },
  });
  const out = await processPr(
    resolver,
    prInput({ number: 300, title: 'chore stuff', body: 'Backport of camunda/other-repo#200', authorLogin: 'monorepo-devops-automation[bot]' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'unattributed');
  assert.equal(out.title, 'chore stuff');
});

test('a resolutionFailed direct attribution still hops to the backport original, same as unattributed', async () => {
  const resolver = fakeResolver({
    200: { body: '## Related issues\ncloses #100', title: 'fix: correct retry backoff' },
  });
  const out = await processPr(
    resolver,
    prInput({
      number: 300,
      title: 'chore stuff',
      body: '## Related issues\ncloses #999\n\nBackport of #200',
      authorLogin: 'monorepo-devops-automation[bot]',
    }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'section');
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
});

test('a section holding only a dead ref reports resolutionFailed and does NOT fall through to the legacy scan', async () => {
  const counts = { originalPulls: 0, resolveCalls: 0 };
  const out = await processPr(
    fakeResolver({}, {}, counts),
    prInput({ body: '## Related issues\ncloses #999\n\n## Notes\nalso mentions #100' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'resolutionFailed');
  assert.equal(counts.resolveCalls, 1);
});

test('a legacy body saying "Related to #N" attributes via the keyword scan', async () => {
  const out = await processPr(fakeResolver(), prInput({ number: 506, body: 'Some prose.\n\nRelated to #100' }), { gateRequiredAt: null });
  assert.equal(out.attribution.source, 'legacyBodyScan');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
});

test('a section that links only a pull request still reaches the legacy scan for a "closes #N" in the body', async () => {
  // The PR-gate now rejects a PR ref in the section, but pre-gate and stable/* PRs carry them,
  // usually with an empty closingIssuesReferences.
  const resolver = fakeResolver();
  const classifyPrAsPull: PipelineResolver = {
    ...resolver,
    async resolveRefs(refs) {
      return (await resolver.resolveRefs(refs)).map((ref) => (ref.number === 300 ? { ...ref, target: 'pullRequest' } : ref));
    },
  };
  const out = await processPr(
    classifyPrAsPull,
    prInput({ number: 507, body: '## Related issues\nrelates to #300\n\n## Notes\nThis closes #100.' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'legacyBodyScan');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
});

// --- A backport's own closing refs (8.9.29 lost #67860/#53653, 8.8.49 lost #70984) ---

/** A bot-shaped backport PR, `merged` on a stable branch. */
function botBackport(number: number, body: string): PipelinePrInput {
  return prInput({ number, title: '[Backport stable/8.9] fix: real work', body, authorLogin: 'monorepo-devops-automation[bot]' });
}

test('a backport keeps the issues it closes itself on top of the original\'s (#68748)', async () => {
  const resolver = fakeResolver({ 54930: { body: '## Related issues\ncloses #52460', title: 'fix: real work' } });
  const out = await processPr(
    resolver,
    botBackport(68748, '⤵️ Backport of #54930 → `stable/8.9`\n\nrelates to #52460\ncloses #67860\ncloses #53653'),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'section');
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [52460, 67860, 53653]);
});

test('a backport adds its own closing ref but not the refs backport-action copied in as "relates to" (#70978)', async () => {
  const resolver = fakeResolver({ 52478: { body: '## Related issues\ncloses #50014', title: 'fix: real work' } });
  const out = await processPr(
    resolver,
    botBackport(
      70978,
      '⤵️ Backport of #52478 → `stable/8.8`\n\nrelates to camunda/camunda#50014 #31218 camunda/camunda#51494\n\ncloses #70984',
    ),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [50014, 70984]);
});

test('a backport with no closing ref of its own inherits only the original\'s issue (#71616)', async () => {
  const resolver = fakeResolver({ 71085: { body: '## Related issues\ncloses #70759', title: 'fix: real work' } });
  const out = await processPr(
    resolver,
    botBackport(71616, '⤵️ Backport of #71085 → `stable/8.10`\n\nrelates to #68194 #69806 #70759'),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'section');
  assert.deepEqual(out.attribution.issueNumbers, [70759]);
});

test('an opt-out ticked on the backport still outranks a closing ref in its own body', async () => {
  const resolver = fakeResolver({ 200: { body: '## Related issues\ncloses #100', title: 'fix: real work' } });
  const out = await processPr(
    resolver,
    botBackport(301, 'Backport of #200\n\ncloses #101\n\n## Related issues\n\n- [x] This PR does not need a linked issue'),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'optOut');
  assert.deepEqual(out.attribution.issueNumbers, []);
});

test('a backport of an unlinked original is attributed by its own closing ref, still as a hop', async () => {
  // given — the original links nothing; the backport closes a branch-specific issue
  const resolver = fakeResolver({ 200: { body: 'no refs here', title: 'fix: real work', mergedAt: '2026-01-01T00:00:00Z' } });

  // when — the gate watermark sits between the original and the backport
  const out = await processPr(resolver, botBackport(302, 'Backport of #200\n\ncloses #101'), {
    gateRequiredAt: '2026-06-01T00:00:00Z',
  });

  // then — the keyword sits outside any section, so it reads as the body scan;
  // the backport's own refs decided, so its own post-gate merge is compared
  assert.equal(out.attribution.source, 'legacyBodyScan');
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [101]);
  assert.equal(out.anomaly, 'post_gate_fallback_attribution');
});

test('a backport adding its own closing ref to an attributed original keeps the original\'s merge time for the anomaly', async () => {
  const resolver = fakeResolver({
    200: { body: '## Related issues\ncloses #100', title: 'fix: real work', mergedAt: '2026-01-01T00:00:00Z' },
  });
  const out = await processPr(resolver, botBackport(306, 'Backport of #200\n\ncloses #101'), {
    gateRequiredAt: '2026-06-01T00:00:00Z',
  });
  assert.deepEqual(out.attribution.issueNumbers, [100, 101]);
  assert.equal(out.anomaly, undefined);
});

test('a dead closing ref on the backport is reported, without changing the inherited attribution', async () => {
  const resolver = fakeResolver({ 200: { body: '## Related issues\ncloses #100', title: 'fix: real work' } });
  const out = await processPr(resolver, botBackport(307, 'Backport of #200\n\ncloses #999'), { gateRequiredAt: null });
  assert.equal(out.attribution.source, 'section');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
  assert.ok(out.attribution.reasons.some((reason) => reason.includes('#999')));
});

test('a manual backport closing an issue in its own Related issues section reads as section', async () => {
  const resolver = fakeResolver({ 200: { body: 'no refs here', title: 'fix: real work' } });
  const out = await processPr(
    resolver,
    prInput({ number: 303, body: '# Description\nBackport of #200 to `stable/8.8`.\n\n## Related issues\ncloses #101' }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'section');
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [101]);
});

// --- Prose about "the backport of #N" is not a marker (8.11.0-alpha2 lost #68205) ---

test('prose about "the backport of #N" is not a hop — the PR keeps its own section (#68217)', async () => {
  const counts = { originalPulls: 0, resolveCalls: 0 };
  const resolver = fakeResolver({ 66033: { body: '## Related issues\n\n- [x] This PR does not need a linked issue', title: 'fix: x' } }, {}, counts);
  const out = await processPr(
    resolver,
    prInput({
      number: 68217,
      body: 'On `stable/8.10`: the backport of #66033 (#67390) makes the web app access check pass.\n\n## Related issues\ncloses #68205',
    }),
    { gateRequiredAt: null },
  );
  assert.equal(out.attribution.source, 'section');
  assert.equal(out.attribution.deliveryPath, 'direct');
  assert.deepEqual(out.attribution.issueNumbers, [68205]);
  assert.equal(counts.originalPulls, 0);
});

test('a manual backport phrased "Manual backport of <url>" still hops (#68891)', async () => {
  // given — the marker is a full URL to this repo, which the real resolver treats as same-repo
  const base = fakeResolver({ 68199: { body: '## Related issues\ncloses #65929', title: 'fix: real work' } });
  const resolver: PipelineResolver = {
    ...base,
    fetchOriginalPull: (number, repo) => base.fetchOriginalPull(number, repo === 'camunda/camunda' ? null : repo),
  };

  // when
  const out = await processPr(
    resolver,
    prInput({
      number: 68891,
      body: 'Manual backport of https://github.com/camunda/camunda/pull/68199\n\n## Related issues\nrelated to #65929',
    }),
    { gateRequiredAt: null },
  );

  // then
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [65929]);
});

test('the bot template "⤵️ Backport of #N → `stable/x`" is a hop', async () => {
  const resolver = fakeResolver({ 200: { body: '## Related issues\ncloses #100', title: 'fix: real work' } });
  const out = await processPr(resolver, botBackport(304, '⤵️ Backport of #200 → `stable/8.9`\n\nrelates to #1234'), {
    gateRequiredAt: null,
  });
  assert.equal(out.attribution.deliveryPath, 'backportHop');
  assert.deepEqual(out.attribution.issueNumbers, [100]);
});
