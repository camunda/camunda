// Statically checks that a new bug issue follows the bug report issue form
// (.github/ISSUE_TEMPLATE/1. bug_report.yml). Plain string checks, no LLM.
//
// Why: the issue automation reads the sections the issue form renders into the
// body (opened_issue_labeler.yml sets component/severity/affects labels from
// them, project automation relies on them too). An issue written without the
// form gets none of that and falls through the triage automation.
//
// Which issues are checked (see isCandidate):
//   - created from the bug form: carries the form's label `kind/bug` or the
//     issue type Bug
//   - created as a blank issue (no labels, no issue type) that looks like a bug
//     report: the title or body says bug, error, exception, crash, ...
//   - already flagged by this check (so a fixed issue gets un-flagged)
// Issues from the other templates (feature request, task, epic, CVE, ...) carry
// their own label or issue type and are left alone, as are bots and pull requests.
//
// What is checked (see findProblems): every field the form marks
// `validations.required: true` must appear as a `### <label>` section and have
// content that is not empty and not GitHub's `_No response_`. The fields are
// read from the form file at runtime, so the check follows the form.
//
// On a problem the script labels the issue and posts ONE comment (found again
// by a hidden marker) that mentions the author. When the issue is edited later
// the same comment is updated, and the label removed once the issue passes.
//
// Uses only Node built-ins and the preinstalled `gh` CLI (authenticated via
// GH_TOKEN), mirroring .github/scripts/esup-backport-warning.mjs. The issue is
// read from the event payload file, never interpolated into a shell command.

import {execFile} from 'node:child_process';
import {readFile} from 'node:fs/promises';
import {promisify} from 'node:util';
import {pathToFileURL} from 'node:url';

const exec = promisify(execFile);

// Existing label, described as "awaiting more information from the author".
export const FLAG_LABEL = 'blocker/info';
export const BUG_LABEL = 'kind/bug';
export const BUG_TYPE = 'bug';
// Identifies our comment so it is updated instead of repeated.
export const MARKER = '<!-- bug-issue-template-check -->';
export const CHOOSER_URL = 'https://github.com/camunda/camunda/issues/new/choose';

// Words that make a blank issue look like a bug report. Deliberately short.
const BUG_WORDS =
  /\b(bugs?|errors?|exceptions?|crash(?:es|ed|ing)?|fail(?:s|ed|ing|ure|ures)?|broken|regressions?|stack ?traces?|not working|doesn'?t work|NPE|NullPointer\w*)\b/i;

/**
 * The form's fields in order: {label, required}. Reads only what is needed
 * from the form YAML (each `- type:` item, its `label:` and `required: true`),
 * so no YAML parser is needed. Items without a label (markdown) are dropped.
 */
export function parseTemplate(yaml) {
  const fields = [];
  let current = null;
  for (const line of yaml.replace(/\r\n/g, '\n').split('\n')) {
    if (/^ {2}- type:/.test(line)) {
      current = {label: null, required: false};
      fields.push(current);
      continue;
    }
    if (!current) continue;
    const label = /^ {6}label:\s*(.*?)\s*$/.exec(line);
    if (label) current.label = label[1].replace(/^(["'])(.*)\1$/, '$2');
    if (/^ {6}required:\s*true\s*$/.test(line)) current.required = true;
  }
  return fields.filter((field) => field.label);
}

/** "<!-- Component -->" -> "Component": the form labels some fields as HTML comments. */
export function displayName(label) {
  return label.replace(/^<!--\s*(.*?)\s*-->$/, '$1');
}

/**
 * The `### <heading>` sections of an issue body as Map(heading -> text).
 * Headings inside fenced code blocks are ignored; the first one of a name wins.
 */
export function parseSections(body) {
  const sections = new Map();
  let heading = null;
  let lines = [];
  let fence = null;
  const close = () => {
    if (heading !== null && !sections.has(heading)) sections.set(heading, lines.join('\n').trim());
  };
  for (const line of (body ?? '').replace(/\r\n/g, '\n').split('\n')) {
    const fenceMatch = /^ {0,3}(```|~~~)/.exec(line);
    if (fenceMatch) {
      if (fence === null) fence = fenceMatch[1];
      else if (fence === fenceMatch[1]) fence = null;
    }
    const headingMatch = fence === null ? /^ {0,3}###\s+(.+?)\s*#*\s*$/.exec(line) : null;
    if (headingMatch) {
      close();
      heading = headingMatch[1];
      lines = [];
    } else {
      lines.push(line);
    }
  }
  close();
  return sections;
}

/** True when a section has nothing in it: blank, or the placeholder GitHub writes for an empty field. */
export function isEmptySection(text) {
  return text === undefined || text === '' || /^_no response_$/i.test(text);
}

/** Required fields that are absent (`missing`) or present but blank (`empty`), as display names. */
export function findProblems(body, fields) {
  const sections = parseSections(body);
  const missing = [];
  const empty = [];
  for (const field of fields.filter((f) => f.required)) {
    if (!sections.has(field.label)) missing.push(displayName(field.label));
    else if (isEmptySection(sections.get(field.label))) empty.push(displayName(field.label));
  }
  return {missing, empty};
}

export function isBot(user) {
  const login = user?.login ?? '';
  return user?.type === 'Bot' || login.endsWith('[bot]');
}

/**
 * Why this issue is checked, or null to leave it alone.
 * 'bug-form' | 'bug-like' | 'flagged'
 */
export function isCandidate(issue) {
  if (issue.pull_request || isBot(issue.user)) return null;
  const labels = (issue.labels ?? []).map((label) => (typeof label === 'string' ? label : label.name));
  const type = (issue.type?.name ?? '').toLowerCase();
  if (labels.includes(BUG_LABEL) || type === BUG_TYPE) return 'bug-form';
  if (labels.includes(FLAG_LABEL)) return 'flagged';
  if (labels.length === 0 && !type && BUG_WORDS.test(`${issue.title ?? ''}\n${issue.body ?? ''}`)) {
    return 'bug-like';
  }
  return null;
}

/** The comment for an issue that does not follow the template. */
export function failureComment({author, missing, empty, reason}) {
  const list = (names) => names.map((name) => `- ${name}`).join('\n');
  const parts = [
    MARKER,
    `Hi @${author}, thanks for the report. This issue does not follow our bug report template. ` +
      'Our triage automation reads the template sections, for example to set the component, severity and affected versions.',
  ];
  if (missing.length > 0) parts.push(`Sections that are missing:\n${list(missing)}`);
  if (empty.length > 0) parts.push(`Sections that are empty:\n${list(empty)}`);
  parts.push(
    `Please edit this issue so that it has the sections of the bug report template (see "Bug Report" at [New issue](${CHOOSER_URL}) for the fields), ` +
      'or open a new issue with the form and close this one. ' +
      'This comment and the label update automatically once the issue is edited. ' +
      'Otherwise a maintainer has to triage the issue manually, which takes longer.',
  );
  if (reason === 'bug-like') {
    parts.push('If this is not a bug report, pick the matching template at the link above instead.');
  }
  return parts.join('\n\n');
}

/** Replaces the failure comment once the issue passes. */
export function resolvedComment({author}) {
  return `${MARKER}\n@${author} thanks, this issue now follows the bug report template.`;
}

/** The existing comment of this check, if any. */
export function findOurComment(comments) {
  return (comments ?? []).find((comment) => isBot(comment.user) && (comment.body ?? '').startsWith(MARKER));
}

/**
 * Checks one issue and applies the result. `gh(args)` runs the GitHub CLI and returns stdout.
 * Returns a short description of what was done, for the log.
 */
export async function checkIssue({issue, action, fields, repo, gh, ghList}) {
  const reason = isCandidate(issue);
  if (!reason) return 'skipped: not a bug issue candidate';
  if (action === 'edited' && issue.state === 'closed') return 'skipped: closed issue';

  const author = issue.user.login;
  const {missing, empty} = findProblems(issue.body, fields);
  const failing = missing.length + empty.length > 0;
  const base = `repos/${repo}/issues/${issue.number}`;
  const hasLabel = (issue.labels ?? []).some((label) => (label.name ?? label) === FLAG_LABEL);

  if (!failing && !hasLabel && action === 'opened') return 'ok: follows the template';

  const existing = findOurComment(await ghList(`${base}/comments?per_page=100`));

  if (failing) {
    const body = failureComment({author, missing, empty, reason});
    if (!hasLabel) await gh(['api', '-X', 'POST', `${base}/labels`, '-f', `labels[]=${FLAG_LABEL}`]);
    if (!existing) {
      await gh(['api', '-X', 'POST', `${base}/comments`, '-f', `body=${body}`]);
      return 'flagged: commented and labeled';
    }
    if (existing.body !== body) {
      await gh(['api', '-X', 'PATCH', `repos/${repo}/issues/comments/${existing.id}`, '-f', `body=${body}`]);
    }
    return 'flagged: updated the existing comment';
  }

  // Passes now. Undo an earlier flag; do nothing when this check never flagged the issue.
  if (!existing && !hasLabel) return 'ok: follows the template';
  if (hasLabel && existing) {
    await removeLabel(gh, base);
  }
  if (existing) {
    const body = resolvedComment({author});
    if (existing.body !== body) {
      await gh(['api', '-X', 'PATCH', `repos/${repo}/issues/comments/${existing.id}`, '-f', `body=${body}`]);
    }
  }
  return 'resolved: now follows the template';
}

async function removeLabel(gh, base) {
  try {
    await gh(['api', '-X', 'DELETE', `${base}/labels/${encodeURIComponent(FLAG_LABEL)}`]);
  } catch (error) {
    if (!`${error.stderr ?? ''}`.includes('HTTP 404')) throw error;
  }
}

async function ghCli(args) {
  const {stdout} = await exec('gh', args, {maxBuffer: 64 * 1024 * 1024});
  return stdout;
}

/** Every item of a paginated list endpoint (one JSON object per line; works on any gh version). */
async function ghListCli(path) {
  const out = await ghCli(['api', '--paginate', '--jq', '.[]', path]);
  return out.split('\n').filter((line) => line.trim()).map((line) => JSON.parse(line));
}

function requireEnv(name) {
  const value = (process.env[name] ?? '').trim();
  if (!value) throw new Error(`Missing required env ${name}`);
  return value;
}

async function main() {
  const event = JSON.parse(await readFile(requireEnv('GITHUB_EVENT_PATH'), 'utf8'));
  if (!event.issue) throw new Error('Not an issues event');
  const fields = parseTemplate(await readFile(requireEnv('TEMPLATE_PATH'), 'utf8'));
  if (!fields.some((field) => field.required)) {
    throw new Error('No required fields found in the bug template; the check cannot run');
  }
  const result = await checkIssue({
    issue: event.issue,
    action: event.action,
    fields,
    repo: requireEnv('GITHUB_REPOSITORY'),
    gh: ghCli,
    ghList: ghListCli,
  });
  console.log(`#${event.issue.number}: ${result}`);
}

if (import.meta.url === pathToFileURL(process.argv[1] ?? '').href) {
  main().catch((error) => {
    console.error(`::error::${error.message}`);
    process.exit(1);
  });
}
