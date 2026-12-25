import {test} from 'node:test';
import assert from 'node:assert/strict';

import {HIDDEN_MARKER, REQUIRED_SECTIONS, alreadyCommented, commentBody, missingSections, isIssueNumber, parseSections, summaryMarkdown} from './bug-template-check.mjs';

const filled = (labelOf = (name) => name) =>
  REQUIRED_SECTIONS.map((name) => `### ${labelOf(name)}\nsome value for ${name}\n`).join('\n');

test('should accept a fully filled bug report', () => {
  assert.deepEqual(missingSections(filled()), []);
});

test('should accept labels wrapped in html comments as the form renders them', () => {
  assert.deepEqual(missingSections(filled((name) => `<!-- ${name} -->`)), []);
});

test('should accept CRLF line endings', () => {
  assert.deepEqual(missingSections(filled().replace(/\n/g, '\r\n')), []);
});

test('should report every section for a free-form body', () => {
  assert.deepEqual(missingSections('Zeebe crashes when I deploy a process, please fix.'), REQUIRED_SECTIONS);
});

test('should report an empty or missing body', () => {
  assert.deepEqual(missingSections(''), REQUIRED_SECTIONS);
  assert.deepEqual(missingSections(undefined), REQUIRED_SECTIONS);
});

test('should report a section that is absent', () => {
  const body = filled().replace('### Severity\nsome value for Severity\n', '');
  assert.deepEqual(missingSections(body), ['Severity']);
});

test('should report sections that are empty or "_No response_"', () => {
  const body = filled()
    .replace('some value for Component', '_No response_')
    .replace('some value for Description', '');
  assert.deepEqual(missingSections(body), ['Component', 'Description']);
});

test('should keep multi-line content and ignore text before the first heading', () => {
  const sections = parseSections('intro\n### Description\nline 1\n\nline 2\n### Severity\nLow');
  assert.equal(sections.get('description'), 'line 1\n\nline 2');
  assert.equal(sections.get('severity'), 'Low');
  assert.equal(sections.size, 2);
});

test('should mention the author and list the missing sections', () => {
  const comment = commentBody('octocat', ['Severity', 'Component']);
  assert.match(comment, /@octocat/);
  assert.match(comment, /\*\*Severity\*\*, \*\*Component\*\*/);
});

test('should say every section is missing or empty when all of them are', () => {
  assert.match(commentBody('octocat', REQUIRED_SECTIONS), /All required sections are missing or empty/);
});

test('should keep the first content of a heading that repeats later in the body', () => {
  const sections = parseSections('### Description\nreal text\n### Steps to reproduce\nx\n### Description\n');
  assert.equal(sections.get('description'), 'real text');
});

test('should detect its own earlier comment', () => {
  assert.equal(alreadyCommented([{body: 'unrelated'}, {body: commentBody('octocat', ['Severity'])}]), true);
  assert.equal(alreadyCommented([{body: 'unrelated'}, {body: HIDDEN_MARKER.slice(0, 8)}]), false);
  assert.equal(alreadyCommented([]), false);
});

test('should keep a user-written sub-heading inside the field it belongs to', () => {
  const body = filled().replace(
    'some value for Description',
    '### Background\nsome real text',
  );
  assert.deepEqual(missingSections(body), []);
});

test('should accept indented headings, closing hashes and repeated spaces in the label', () => {
  const body = '  ### Severity ###\nLow\n### Steps  to   reproduce\nx';
  const sections = parseSections(body);
  assert.equal(sections.get('severity'), 'Low');
  assert.equal(sections.get('steps to reproduce'), 'x');
});

const summaryOf = (outcome, extra = {}) =>
  summaryMarkdown({repo: 'camunda/camunda', number: '7', author: 'octocat', missing: ['Severity'], outcome, ...extra});

test('should summarize a compliant issue without a comment', () => {
  const summary = summaryOf('follows', {missing: []});
  assert.match(summary, /\[#7\]\(https:\/\/github.com\/camunda\/camunda\/issues\/7\)/);
  assert.match(summary, /follows the bug template/);
  assert.doesNotMatch(summary, /Comment/);
});

test('should summarize a posted comment with its link and text', () => {
  const summary = summaryOf('commented', {commentUrl: 'https://github.com/camunda/camunda/issues/7#issuecomment-1'});
  assert.match(summary, /Missing sections: Severity/);
  assert.match(summary, /\[Comment posted\]\(https:\/\/github.com\/camunda\/camunda\/issues\/7#issuecomment-1\)/);
  assert.match(summary, /> Hi @octocat/);
  assert.doesNotMatch(summary, /bug-template-check -->/);
});

test('should label a dry run and an already commented issue', () => {
  assert.match(summaryOf('dry-run'), /Dry run: nothing was posted/);
  assert.match(summaryOf('already-commented'), /already has the template comment, nothing posted/);
});

test('should accept only plain issue numbers', () => {
  assert.equal(isIssueNumber('123'), true);
  for (const value of ['#123', '123.', '12 3', '', '1/2', undefined]) assert.equal(isIssueNumber(value), false, `${value}`);
});

test('should link the workflow run that posted the comment and sign off', () => {
  const comment = commentBody('octocat', ['Severity'], 'https://github.com/camunda/camunda/actions/runs/42');
  assert.match(comment, /\[workflow run\]\(https:\/\/github.com\/camunda\/camunda\/actions\/runs\/42\)/);
  assert.match(comment, /Best wishes from QA - Department$/);
});

test('should leave out the run link when there is no run', () => {
  assert.doesNotMatch(commentBody('octocat', ['Severity']), /workflow run/);
});
