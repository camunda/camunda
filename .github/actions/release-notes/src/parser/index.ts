import type { ParsedRef, RefKind } from '../types';

/**
 * Pure, section-scoped reference parser, shared verbatim with the generator
 * — no IO, no repo awareness. Cross-repo detection and issue-vs-PR
 * classification belong to the Resolver, not here.
 */

/** The template's opt-out phrase. Kept as an exported constant so the PR template
 *  and the parser cannot drift (enforced by the repo-constant grep in CI). */
export const OPT_OUT_PHRASE = 'this pr does not need a linked issue';

/** The section whose refs the gate evaluates. */
export const SECTION_HEADING = 'Related issues';

// GitHub's closing keywords + our custom "completes". Case-insensitive.
const CLOSING = /^(?:close[sd]?|fix(?:e[sd])?|resolve[sd]?|completes?)$/i;
const RELATES = /^relate[sd]?\s+to$/i;
const BACKPORT = /^backport\s+of$/i;

// Optional keyword prefix shared by both ref shapes.
const KW = String.raw`(?:\b(close[sd]?|fix(?:e[sd])?|resolve[sd]?|completes?|relate[sd]?\s+to|backport\s+of)\b[\s:]+)?`;
const OWNER_REPO = String.raw`([A-Za-z0-9][\w.-]*\/[A-Za-z0-9][\w.-]*)`;

// "closes #12", "camunda/other#7", bare "#12".
const SHORTHAND = new RegExp(KW + `(?:${OWNER_REPO})?#(\\d+)`, 'gi');
// Full GitHub URLs: ".../owner/repo/issues/12" or ".../pull/12".
const URL = new RegExp(
  KW + String.raw`https?:\/\/github\.com\/${OWNER_REPO}\/(?:issues|pull)\/(\d+)`,
  'gi',
);

/** "Backport of #N" is a marker however it is phrased ("Manual backport of",
 *  "This is a manual backport of"), except in prose ABOUT a backport: right
 *  after "the" ("the backport of #N", "the 8.8 backport of #N") or a negation
 *  ("not a backport of #N", "isn't a ..."), on the same line, with at most
 *  one token between — one not ending a clause, so "Fixes the flake. Backport
 *  of #N" is still a marker. */
const PROSE_BEFORE_BACKPORT = /(?:\bthe|\bnot\s+a|\bisn['’]t\s+a)(?:\s+\S*[^\s.,;:!?])?\s*$/i;

function isProse(text: string, index: number): boolean {
  const lineStart = text.lastIndexOf('\n', index - 1) + 1;
  return PROSE_BEFORE_BACKPORT.test(text.slice(lineStart, index));
}

function kindOf(keyword: string | null): RefKind {
  if (keyword && BACKPORT.test(keyword)) return 'backport';
  if (keyword && RELATES.test(keyword)) return 'contributor';
  if (keyword && CLOSING.test(keyword)) return 'closing';
  return 'contributor'; // bare "#N"
}

/** Strips before any parsing — the PR template's own instructional
 *  `<!-- closes #1234 -->` block is invisible in the rendered body, and a
 *  PR that leaves the boilerplate untouched must not be attributed to it. */
export function stripHtmlComments(text: string): string {
  return text.replace(/<!--[\s\S]*?-->/g, '');
}

/** A reviewer citing an example (`` `closes #1234` `` in prose, or a fenced
 *  snippet) must not be mistaken for the author's own ref or opt-out tick. */
export function stripCode(text: string): string {
  return text.replace(/```[\s\S]*?```/g, '').replace(/`[^`\n]*`/g, '');
}

/** Extract every reference from the given text (already scoped by the caller). */
export function parseRefs(text: string): ParsedRef[] {
  text = stripCode(stripHtmlComments(text));
  const refs: ParsedRef[] = [];
  const seen = new Set<number>(); // dedupe by match offset

  const push = (match: RegExpExecArray, repo: string | null, num: string) => {
    if (seen.has(match.index)) return;
    seen.add(match.index);
    let keyword = match[1] ? match[1].toLowerCase().replace(/\s+/g, ' ') : null;
    let raw = match[0].trim();
    if (keyword !== null && BACKPORT.test(keyword) && isProse(text, match.index)) {
      // Demoted to the bare ref it would be without the keyword.
      keyword = null;
      raw = raw.slice(match[1]!.length).replace(/^[\s:]+/, '');
    }
    refs.push({
      raw,
      number: Number(num),
      repo: repo ?? null,
      keyword,
      kind: kindOf(keyword),
      index: match.index,
    });
  };

  for (const match of text.matchAll(URL)) push(match, match[2] ?? null, match[3]!);
  for (const match of text.matchAll(SHORTHAND)) push(match, match[2] ?? null, match[3]!);

  return refs.sort((first, second) => first.index - second.index);
}

/** Everything after the matching heading up to the next heading (or EOF), or null if absent. */
export function extractSection(body: string, heading = SECTION_HEADING): string | null {
  const lines = stripHtmlComments(body).split(/\r?\n/);
  const headingRe = new RegExp(`^#{1,6}\\s+${escapeRe(heading)}\\s*$`, 'i');
  const start = lines.findIndex((line) => headingRe.test(line.trim()));
  if (start < 0) return null;
  const rest = lines.slice(start + 1);
  const end = rest.findIndex((line) => /^#{1,6}\s+\S/.test(line.trim()));
  return (end < 0 ? rest : rest.slice(0, end)).join('\n');
}

/** True when the opt-out checkbox is present and ticked. */
export function isOptOutTicked(body: string): boolean {
  const re = new RegExp(String.raw`^\s*[-*]\s*\[x\]\s*.*${escapeRe(OPT_OUT_PHRASE)}`, 'im');
  return re.test(stripCode(stripHtmlComments(body)));
}

function escapeRe(literal: string): string {
  return literal.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}
