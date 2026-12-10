import assert from 'node:assert/strict';
import { test } from 'node:test';
import { extractSection, isOptOutTicked, parseRefs } from '../src/parser';

test('extractSection slices the Related issues body up to the next heading', () => {
  const body = ['## Description', 'x', '## Related issues', 'closes #12', '', '## Checklist', '- [ ] a'].join('\n');
  assert.equal(extractSection(body), 'closes #12\n');
});

test('extractSection is case-insensitive and returns null when absent', () => {
  assert.equal(extractSection('## RELATED ISSUES\ncloses #1'), 'closes #1');
  assert.equal(extractSection('## Something else\ncloses #1'), null);
});

test('extractSection reads to EOF when no trailing heading', () => {
  assert.equal(extractSection('## Related issues\ncloses #7'), 'closes #7');
});

test('parseRefs classifies every closing keyword variant', () => {
  for (const kw of ['close', 'closes', 'closed', 'fix', 'fixes', 'fixed', 'resolve', 'resolves', 'resolved', 'completes']) {
    const [ref] = parseRefs(`${kw} #42`);
    assert.equal(ref?.kind, 'closing', `${kw} should be closing`);
    assert.equal(ref?.number, 42);
  }
});

test('parseRefs treats "relates to" and bare #N as contributor', () => {
  assert.equal(parseRefs('relates to #5')[0]?.kind, 'contributor');
  assert.equal(parseRefs('see #5 for context')[0]?.kind, 'contributor');
});

test('parseRefs marks "Backport of #N" as backport', () => {
  const [ref] = parseRefs('Backport of #99');
  assert.equal(ref?.kind, 'backport');
  assert.equal(ref?.number, 99);
});

test('parseRefs records the explicit owner/repo prefix (cross-repo left to resolver)', () => {
  const [ref] = parseRefs('closes camunda/other#7');
  assert.equal(ref?.repo, 'camunda/other');
  assert.equal(ref?.number, 7);
});

test('parseRefs parses full GitHub URLs', () => {
  const refs = parseRefs('fixes https://github.com/camunda/camunda/issues/321');
  assert.equal(refs[0]?.number, 321);
  assert.equal(refs[0]?.kind, 'closing');
  assert.equal(refs[0]?.repo, 'camunda/camunda');
});

test('parseRefs ignores markdown headings and colon separators', () => {
  assert.equal(parseRefs('## Related issues').length, 0);
  assert.equal(parseRefs('closes: #8')[0]?.number, 8);
});

test('HTML comments are stripped so template boilerplate is not parsed as a ref', () => {
  // The PR template ships an instructional comment inside "## Related issues".
  const body = ['## Related issues', '<!-- e.g. closes #1234 to auto-close on merge -->', ''].join('\n');
  assert.equal(parseRefs(extractSection(body) ?? '').length, 0);
  // A multi-line comment naming a ref is likewise ignored.
  const multiline = 'closes #1234\nline\n-->';
  assert.equal(parseRefs(`<!-- ${multiline}`).length, 0);
});

test('a commented-out opt-out checkbox does not count as ticked', () => {
  assert.equal(isOptOutTicked('<!-- - [x] This PR does not need a linked issue -->'), false);
});

test('inline and fenced code are stripped so quoted examples are not parsed as refs', () => {
  assert.equal(parseRefs('e.g. `closes #1234` is how you link an issue').length, 0);
  const fenced = ['```', 'closes #1234', '```'].join('\n');
  assert.equal(parseRefs(fenced).length, 0);
  // A real ref outside the code still counts.
  assert.equal(parseRefs('`closes #1` — actually closes #2')[0]?.number, 2);
});

test('a code-quoted opt-out checkbox does not count as ticked', () => {
  assert.equal(isOptOutTicked('`- [x] This PR does not need a linked issue`'), false);
  const fenced = ['```', '- [x] This PR does not need a linked issue', '```'].join('\n');
  assert.equal(isOptOutTicked(fenced), false);
});

test('isOptOutTicked only fires on a ticked checkbox with the phrase', () => {
  assert.equal(isOptOutTicked('- [x] This PR does not need a linked issue'), true);
  assert.equal(isOptOutTicked('- [ ] This PR does not need a linked issue'), false);
  assert.equal(isOptOutTicked('This PR does not need a linked issue'), false);
});

test('parseRefs keeps "related to" as its keyword, like "relates to"', () => {
  // The keyword-only legacy scan drops refs without one, so "Related to #N" must not read as bare.
  const [ref] = parseRefs('Related to #35247');
  assert.equal(ref?.keyword, 'related to');
  assert.equal(ref?.kind, 'contributor');
});

test('parseRefs reads "Backport of #N" as the marker however the author phrased it', () => {
  for (const [body, number] of [
    ['⤵️ Backport of #54930 → `stable/8.9`', 54930],
    ['# Description\nBackport of #68891 to `stable/8.8`.', 68891],
    ['Manual backport of #67878 to `main`: keeps the fix', 67878],
    ['Manual backport of https://github.com/camunda/camunda/pull/61855 without the test changes', 61855],
    ['This is a manual backport of #50804 to `stable/8.9`.', 50804],
    ['This PR contains manual backport of https://github.com/camunda/camunda/pull/42856', 42856],
    ['- [x] Backport of #5', 5],
    ['1. Backport of #5', 5],
    ['Fixes the flake. Backport of #5', 5],
  ] as const) {
    const markers = parseRefs(body).filter((ref) => ref.kind === 'backport');
    assert.deepEqual(markers.map((ref) => ref.number), [number], body);
  }
});

test('parseRefs never read a markdown-linked "backport of [#N](url)" as a marker, and still does not', () => {
  const body = 'Manual backport of [#66967](https://github.com/camunda/camunda/pull/66967), with a conflict resolved';
  assert.ok(!parseRefs(body).some((ref) => ref.kind === 'backport'));
});

test('parseRefs keeps a cross-repo marker\'s repo', () => {
  const [ref] = parseRefs('Backport of camunda/other#7');
  assert.equal(ref?.kind, 'backport');
  assert.equal(ref?.repo, 'camunda/other');
});

test('parseRefs reads prose about "the backport of #N" or a negated one as a bare ref, not a marker', () => {
  for (const [body, number] of [
    ['On `stable/8.10`: the backport of #66033 (#67390) makes the check pass.', 66033], // #68217
    ['Follows #69694, the backport of #69640.', 69640],
    ['The backport of #69331 added the flag.', 69331],
    ['Same as the 8.8 backport of camunda/camunda#65015.', 65015],
    ['This is not a backport of #61864', 61864], // #71046
    ['This isn\'t a backport of #61864', 61864],
    ['This is not the backport of #61864', 61864],
  ] as const) {
    const refs = parseRefs(body);
    assert.ok(!refs.some((ref) => ref.kind === 'backport'), body);
    const mention = refs.find((ref) => ref.number === number);
    assert.equal(mention?.kind, 'contributor', body);
    assert.equal(mention?.keyword, null, body);
  }
});

test('a demoted backport mention keeps only the ref as its raw text', () => {
  const [ref] = parseRefs('The backport of #69331 added the flag.');
  assert.equal(ref?.raw, '#69331');
});
