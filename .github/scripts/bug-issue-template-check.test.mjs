import {test} from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

import {
  FLAG_LABEL,
  MARKER,
  checkIssue,
  failureComment,
  findProblems,
  isCandidate,
  parseSections,
  parseTemplate,
} from './bug-issue-template-check.mjs';

const TEMPLATE = readFileSync(new URL('../ISSUE_TEMPLATE/1. bug_report.yml', import.meta.url), 'utf8');
const fields = parseTemplate(TEMPLATE);

// What GitHub renders from the bug form (see e.g. camunda/camunda#71888).
const COMPLIANT = `### <!-- Component -->

<!-- Zeebe- -->

### <!-- Affected version -->

<!-- -8.6 -->, <!-- -8.7 -->

### <!-- Severity -->

<!-- Low- -->

### <!-- Likelihood -->

<!-- Low_ -->

### <!-- Discovered by -->

<!-- Load Tests+ -->

### Description

It breaks.

### Steps to reproduce

1. do this

### Current behavior

Fails.

### Expected behavior

Works.

### Workaround

_No response_

### Environment

SM

### Version

- Component Version: 8.9.1

### Rootcause

_No response_
`;

const without = (body, heading) => body.replace(new RegExp(`### ${heading}\\n\\n[^#]*`), '');
const blank = (body, heading) => body.replace(new RegExp(`(### ${heading}\\n\\n)[^#]*`), '$1_No response_\n\n');

test('parseTemplate reads the required fields of the bug form', () => {
  const required = fields.filter((field) => field.required).map((field) => field.label);
  assert.deepEqual(required, [
    '<!-- Component -->',
    '<!-- Affected version -->',
    '<!-- Severity -->',
    '<!-- Likelihood -->',
    'Description',
    'Steps to reproduce',
    'Current behavior',
    'Expected behavior',
    'Environment',
    'Version',
  ]);
  assert.ok(fields.some((field) => field.label === 'Workaround' && !field.required));
});

test('a body rendered from the bug form passes', () => {
  assert.deepEqual(findProblems(COMPLIANT, fields), {missing: [], empty: []});
  assert.deepEqual(findProblems(COMPLIANT.replace(/\n/g, '\r\n'), fields), {missing: [], empty: []});
});

test('a free-text body reports every required section as missing', () => {
  const {missing, empty} = findProblems('Zeebe crashes when I deploy a process.\n\nStack trace: ...', fields);
  assert.equal(missing.length, 10);
  assert.deepEqual(empty, []);
  assert.ok(missing.includes('Component'));
  assert.ok(missing.includes('Steps to reproduce'));
});

test('an empty body and a null body report everything missing', () => {
  assert.equal(findProblems('', fields).missing.length, 10);
  assert.equal(findProblems(null, fields).missing.length, 10);
});

test('empty and _No response_ required sections are reported, optional ones are not', () => {
  let body = blank(COMPLIANT, 'Description');
  body = body.replace(/(### Expected behavior\n\n)[^#]*/, '$1\n\n');
  body = blank(body, 'Rootcause');
  assert.deepEqual(findProblems(body, fields), {missing: [], empty: ['Description', 'Expected behavior']});
});

test('a removed required section is reported as missing', () => {
  assert.deepEqual(findProblems(without(COMPLIANT, 'Current behavior'), fields), {
    missing: ['Current behavior'],
    empty: [],
  });
});

test('headings inside code fences are not sections', () => {
  const body = COMPLIANT.replace('It breaks.', 'It breaks:\n\n```\n### Version\n\n```\n');
  assert.equal(parseSections(body).get('Description').includes('### Version'), true);
  assert.deepEqual(findProblems(body, fields), {missing: [], empty: []});
});

test('isCandidate: bug form, blank bug-like issue, flagged issue; not other templates, bots, or PRs', () => {
  const user = {login: 'octocat', type: 'User'};
  assert.equal(isCandidate({user, labels: [{name: 'kind/bug'}]}), 'bug-form');
  assert.equal(isCandidate({user, labels: [], type: {name: 'Bug'}}), 'bug-form');
  assert.equal(isCandidate({user, labels: [], title: 'Zeebe throws an exception on start'}), 'bug-like');
  assert.equal(isCandidate({user, labels: [{name: FLAG_LABEL}], title: 'x'}), 'flagged');
  assert.equal(isCandidate({user, labels: [], title: 'Add a button', body: 'Please add it'}), null);
  assert.equal(isCandidate({user, labels: [{name: 'kind/task'}], title: 'Fix the error handling'}), null);
  assert.equal(isCandidate({user, labels: [], type: {name: 'Task'}, title: 'Fix the crash'}), null);
  assert.equal(isCandidate({user: {login: 'renovate[bot]', type: 'Bot'}, labels: [{name: 'kind/bug'}]}), null);
  assert.equal(isCandidate({user, labels: [{name: 'kind/bug'}], pull_request: {}}), null);
});

test('failureComment mentions the author, lists the problems and has the marker', () => {
  const text = failureComment({author: 'octocat', missing: ['Component'], empty: ['Description'], reason: 'bug-form'});
  assert.ok(text.startsWith(MARKER));
  assert.ok(text.includes('@octocat'));
  assert.ok(text.includes('- Component'));
  assert.ok(text.includes('- Description'));
  assert.ok(text.includes('manually'));
  assert.ok(!text.includes('not a bug report'));
  assert.ok(failureComment({author: 'a', missing: [], empty: ['Version'], reason: 'bug-like'}).includes('not a bug report'));
});

// A fake `gh`: records calls; comments are the existing comments on the issue.
function harness(comments = []) {
  const calls = [];
  return {
    calls,
    gh: async (args) => {
      calls.push(args);
      return '';
    },
    ghList: async () => comments,
  };
}

const issue = (over = {}) => ({
  number: 7,
  state: 'open',
  user: {login: 'octocat', type: 'User'},
  labels: [{name: 'kind/bug'}],
  body: 'free text',
  ...over,
});
const run = (h, i, action = 'opened') =>
  checkIssue({issue: i, action, fields, repo: 'camunda/camunda', gh: h.gh, ghList: h.ghList});

test('opened bug without template: labels and posts one comment', async () => {
  const h = harness();
  assert.equal(await run(h, issue()), 'flagged: commented and labeled');
  assert.equal(h.calls.length, 2);
  assert.ok(h.calls[0].join(' ').includes('POST repos/camunda/camunda/issues/7/labels'));
  assert.ok(h.calls[0].includes(`labels[]=${FLAG_LABEL}`));
  assert.ok(h.calls[1].join(' ').includes('POST repos/camunda/camunda/issues/7/comments'));
});

test('opened bug that follows the template: no calls', async () => {
  const h = harness();
  assert.equal(await run(h, issue({body: COMPLIANT})), 'ok: follows the template');
  assert.equal(h.calls.length, 0);
});

test('opened issue of another template: no calls', async () => {
  const h = harness();
  assert.match(await run(h, issue({labels: [{name: 'kind/task'}]})), /^skipped/);
  assert.equal(h.calls.length, 0);
});

test('edited and still failing: updates the comment, never posts a second one', async () => {
  const stale = {id: 99, user: {type: 'Bot', login: 'github-actions[bot]'}, body: `${MARKER}\nold`};
  const h = harness([stale]);
  const flagged = issue({labels: [{name: 'kind/bug'}, {name: FLAG_LABEL}]});
  assert.equal(await run(h, flagged, 'edited'), 'flagged: updated the existing comment');
  assert.equal(h.calls.length, 1);
  assert.ok(h.calls[0].join(' ').includes('PATCH repos/camunda/camunda/issues/comments/99'));
});

test('edited and unchanged failure: no calls', async () => {
  const body = failureComment({
    author: 'octocat',
    missing: findProblems('free text', fields).missing,
    empty: [],
    reason: 'bug-form',
  });
  const h = harness([{id: 99, user: {type: 'Bot', login: 'github-actions[bot]'}, body}]);
  const flagged = issue({labels: [{name: 'kind/bug'}, {name: FLAG_LABEL}]});
  await run(h, flagged, 'edited');
  assert.equal(h.calls.length, 0);
});

test('edited and now passing: removes the label and updates the comment', async () => {
  const stale = {id: 99, user: {type: 'Bot', login: 'github-actions[bot]'}, body: `${MARKER}\nold`};
  const h = harness([stale]);
  const flagged = issue({labels: [{name: 'kind/bug'}, {name: FLAG_LABEL}], body: COMPLIANT});
  assert.equal(await run(h, flagged, 'edited'), 'resolved: now follows the template');
  assert.equal(h.calls.length, 2);
  assert.ok(h.calls[0].join(' ').includes('DELETE repos/camunda/camunda/issues/7/labels/blocker%2Finfo'));
  assert.ok(h.calls[1].join(' ').includes('PATCH repos/camunda/camunda/issues/comments/99'));
});

test('edited and passing but never flagged: no calls', async () => {
  const h = harness();
  assert.equal(await run(h, issue({body: COMPLIANT}), 'edited'), 'ok: follows the template');
  assert.equal(h.calls.length, 0);
});

test('a comment by a person that quotes the marker is not ours', async () => {
  const h = harness([{id: 5, user: {type: 'User', login: 'someone'}, body: `${MARKER} quoted`}]);
  await run(h, issue());
  assert.ok(h.calls.some((call) => call.join(' ').includes('POST repos/camunda/camunda/issues/7/comments')));
});

test('edited blank bug-like issue that was edited into the template is not touched when never flagged', async () => {
  const h = harness();
  const blankIssue = issue({labels: [], title: 'Crash on start', body: COMPLIANT});
  await run(h, blankIssue, 'edited');
  assert.equal(h.calls.length, 0);
});

test('edited closed issue is skipped', async () => {
  const h = harness();
  assert.match(await run(h, issue({state: 'closed'}), 'edited'), /^skipped/);
});
