// Checks that a bug issue was filed with the bug report issue form
// (.github/ISSUE_TEMPLATE/1. bug_report.yml) and, when it was not, comments on
// the issue and mentions the author so they re-file or fill in the template.
//
// The issue form renders every field as a `### <label>` section of the body.
// Issues created by hand, by API or by an AI agent often skip that structure,
// which breaks the label automation and triage that read those sections.
//
// Comment only: nothing is closed or labelled. One comment per issue. Keep REQUIRED_SECTIONS
// in sync with the fields of the form that have `required: true`.
//
// The workflow runs on `opened`, and when the Bug type or the kind/bug label is added later
// (API and agent flows often set them in a second call). The hidden marker keeps it to one
// comment. It can also be run by hand for any issue.
//
// Env: ISSUE_NUMBER, GITHUB_REPOSITORY, GH_TOKEN. The issue is always read from the API, so a
// run that waited in the queue sees the author's latest edits. Bot authors are skipped.
// DRY_RUN=true prints the verdict and the comment instead of posting it.
// Uses only Node built-ins and the preinstalled `gh` CLI, like
// .github/scripts/esup-backport-warning.mjs.

import {execFile} from 'node:child_process';
import {appendFileSync} from 'node:fs';
import {promisify} from 'node:util';
import {pathToFileURL} from 'node:url';

const exec = promisify(execFile);

export const REQUIRED_SECTIONS = [
  'Component',
  'Affected version',
  'Severity',
  'Likelihood',
  'Description',
  'Steps to reproduce',
  'Current behavior',
  'Expected behavior',
  'Environment',
  'Version',
];

// Every field of the form. Only these headings start a new section, so a `###` heading the
// author wrote inside a field stays part of that field's text.
const KNOWN_SECTIONS = new Set(
  [
    ...REQUIRED_SECTIONS,
    'Discovered by',
    'Discovery method',
    'Workaround',
    'Rootcause',
    'Solution ideas',
    'Dev -> QA handover',
    'Links',
    'Automated Test Impact',
  ].map((name) => name.toLowerCase()),
);

// What GitHub renders for an optional or unselected field.
const EMPTY_VALUES = new Set(['', '_no response_', 'none']);

/** Sections of an issue-form body: lower-cased heading -> trimmed content. */
export function parseSections(body) {
  const sections = new Map();
  let current = null;
  for (const line of (body ?? '').replace(/\r\n/g, '\n').split('\n')) {
    const heading = /^ {0,3}###\s+(.*?)(?:\s+#+)?\s*$/.exec(line);
    // The form labels are wrapped in HTML comments (`<!-- Component -->`).
    const label = heading?.[1].replace(/^<!--\s*(.*?)\s*-->$/, '$1').replace(/\s+/g, ' ').toLowerCase();
    if (label !== undefined && KNOWN_SECTIONS.has(label)) {
      current = label;
      // A repeated heading inside a field's text must not wipe the first content.
      if (!sections.has(current)) sections.set(current, []);
    } else if (current !== null && sections.has(current)) {
      sections.get(current).push(line);
    }
  }
  return new Map([...sections].map(([name, lines]) => [name, lines.join('\n').trim()]));
}

/** Required sections that are missing from the body or have no content. */
export function missingSections(body) {
  const sections = parseSections(body);
  return REQUIRED_SECTIONS.filter((name) => {
    const content = sections.get(name.toLowerCase());
    return content === undefined || EMPTY_VALUES.has(content.toLowerCase());
  });
}

/** A plain issue number, as the manual run takes it as free text. */
export function isIssueNumber(value) {
  return /^\d+$/.test(value ?? '');
}

export const HIDDEN_MARKER = '<!-- bug-template-check -->';

/** True when one of the issue's comments is this script's earlier comment. */
export function alreadyCommented(comments) {
  return comments.some((comment) => (comment.body ?? '').includes(HIDDEN_MARKER));
}

export function commentBody(author, missing, runUrl) {
  const all = missing.length === REQUIRED_SECTIONS.length;
  return [
    HIDDEN_MARKER,
    `Hi @${author}, this bug report does not follow our bug report template, which our automation and triage rely on.`,
    '',
    all
      ? 'All required sections are missing or empty.'
      : `These required sections are missing or empty: ${missing.map((name) => `**${name}**`).join(', ')}.`,
    '',
    'Please edit the issue to fill them in, or re-file it with the ' +
      '[bug report template](https://github.com/camunda/camunda/issues/new?template=1.+bug_report.yml). ' +
      'Without it we may not be able to triage the issue.',
    '',
    ...(runUrl ? [`This comment was posted by a [workflow run](${runUrl}) because the issue is a bug.`, ''] : []),
    'Best wishes from QA - Department',
  ].join('\n');
}

/** Markdown for the job summary: the issue checked, the verdict and the comment, if any. */
export function summaryMarkdown({repo, number, author, missing, outcome, commentUrl, runUrl}) {
  const issue = `[#${number}](https://github.com/${repo}/issues/${number}) by @${author}`;
  if (outcome === 'follows') return `### Bug template check\n\n${issue} follows the bug template.\n`;
  const lines = ['### Bug template check', '', `Checked ${issue}.`, '', `Missing sections: ${missing.join(', ')}`, ''];
  if (outcome === 'commented') lines.push(`[Comment posted](${commentUrl}):`);
  if (outcome === 'dry-run') lines.push('Dry run: nothing was posted. The comment would be:');
  if (outcome === 'already-commented') lines.push('The issue already has the template comment, nothing posted. The comment is:');
  const text = commentBody(author, missing, runUrl).replace(HIDDEN_MARKER, '').trim();
  lines.push('', ...text.split('\n').map((line) => `> ${line}`.trimEnd()), '');
  return lines.join('\n');
}

function writeSummary(markdown) {
  if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, `${markdown}\n`);
}

async function gh(args) {
  const {stdout} = await exec('gh', args, {maxBuffer: 64 * 1024 * 1024});
  return stdout;
}

function requireEnv(name) {
  const value = (process.env[name] ?? '').trim();
  if (!value) throw new Error(`Missing required env ${name}`);
  return value;
}

async function main() {
  const repo = requireEnv('GITHUB_REPOSITORY');
  const {GITHUB_SERVER_URL: server, GITHUB_RUN_ID: runId} = process.env;
  const runUrl = server && runId ? `${server}/${repo}/actions/runs/${runId}` : undefined;
  const number = requireEnv('ISSUE_NUMBER');
  if (!isIssueNumber(number)) throw new Error(`ISSUE_NUMBER must be a plain issue number, got: ${number}`);

  const issue = JSON.parse(await gh(['api', `repos/${repo}/issues/${number}`]));
  const author = issue.user.login;
  if (issue.user.type === 'Bot') return console.log(`#${number} was opened by a bot, skipped`);

  const missing = missingSections(issue.body);
  const summary = (outcome, commentUrl) =>
    writeSummary(summaryMarkdown({repo, number, author, missing, outcome, commentUrl, runUrl}));
  if (missing.length === 0) {
    summary('follows');
    return console.log(`#${number} follows the bug template`);
  }

  // The workflow also runs when the Bug type or kind/bug label is added after creation.
  const out = await gh(['api', '--paginate', '--jq', '.[]', `repos/${repo}/issues/${number}/comments?per_page=100`]);
  const comments = out.split('\n').filter((line) => line.trim()).map((line) => JSON.parse(line));
  if (alreadyCommented(comments)) {
    summary('already-commented');
    return console.log(`#${number} already has the template comment`);
  }

  if (process.env.DRY_RUN === 'true') {
    summary('dry-run');
    return console.log(`Dry run, would comment on #${number}, missing: ${missing.join(', ')}\n\n${commentBody(author, missing, runUrl)}`);
  }

  const posted = JSON.parse(
    await gh(['api', '-X', 'POST', `repos/${repo}/issues/${number}/comments`, '-f', `body=${commentBody(author, missing, runUrl)}`]),
  );
  summary('commented', posted.html_url);
  console.log(`Commented on #${number}, missing: ${missing.join(', ')}`);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  main().catch((error) => {
    console.error(`::error::${error.message}`);
    process.exit(1);
  });
}
