/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
// Shared logic of the Optimize delivery harness. The first half is pure (unit tested in
// harness.test.mjs): the same input always gives the same result. The second half touches git,
// the file system and Maven.

import { execFileSync, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync, mkdirSync, readFileSync, readdirSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

export const HERE = dirname(fileURLToPath(import.meta.url));

// ---------- pure logic ----------

export const sha256 = (text) => createHash('sha256').update(text).digest('hex');
export const normalize = (text) => (text ?? '').replace(/\r\n?/g, '\n').replace(/[ \t]+$/gm, '').trim() + '\n';
export const matchesAnyRegex = (path, patterns) => patterns.some((p) => new RegExp(p).test(path));
export const inScope = (path, config) => config.scopePaths.some((p) => path.startsWith(p));
export const isProduction = (path, config) => matchesAnyRegex(path, config.productionPatterns);
export const isTest = (path, config) => matchesAnyRegex(path, config.testPatterns);
export const isProtected = (path, config) => config.protectedPaths.some((p) => path === p || path.startsWith(p));
export const scenarioTag = (ticket, k) => `scenario-${ticket}-${k}`;

/** Markdown issue body -> { sections: { title: text }, criteria: [text] }. */
export function parseTicket(body) {
  const sections = {};
  let current = null;
  for (const line of normalize(body).split('\n')) {
    const h = /^#{2,4}\s+(.+?)\s*$/.exec(line);
    if (h) {
      current = h[1];
      sections[current] = [];
    } else if (current) {
      sections[current].push(line);
    }
  }
  for (const k of Object.keys(sections)) {
    sections[k] = sections[k].join('\n').replace(/<!--[\s\S]*?-->/g, '').trim();
  }
  const criteria = (sections['Acceptance criteria'] ?? '')
    .split('\n')
    .map((l) => /^\s*[-*]\s*\[[ xX]\]\s*(.+?)\s*$/.exec(l))
    .filter(Boolean)
    .map((m) => m[1]);
  const dependsOn = [...new Set([...normalize(body).matchAll(/Depends on ([^\n]*)/gi)].flatMap((m) => [...m[1].matchAll(/#(\d+)/g)].map((x) => Number(x[1]))))].sort((a, b) => a - b);
  return { sections, criteria, dependsOn };
}

const STEP = /^(Given|When|Then|And|But|\*)\s+(.+)$/;

/** Minimal Gherkin parser. Returns { feature, tags, background, scenarios, exemptions, errors }. */
export function parseFeature(text) {
  const out = { feature: null, tags: [], background: [], scenarios: [], exemptions: [], errors: [] };
  let pendingTags = [];
  let target = null; // steps array being filled
  let scenario = null;
  let examples = null;
  let inDocString = false;
  let seenFeatureBody = false;
  normalize(text).split('\n').forEach((raw, i) => {
    const line = raw.trim();
    const n = i + 1;
    if (inDocString) {
      if (line.startsWith('"""') || line.startsWith('```')) inDocString = false;
      return;
    }
    if (line === '') return;
    if (line.startsWith('"""') || line.startsWith('```')) {
      inDocString = true;
      return;
    }
    if (line.startsWith('#')) {
      const ex = /^#\s*harness:\s*ac-(\d+)\s+not-a-scenario\s+(.+)$/.exec(line);
      if (ex) out.exemptions.push({ criterion: Number(ex[1]), reason: ex[2].trim(), line: n });
      return;
    }
    if (line.startsWith('@')) {
      pendingTags.push(...line.split(/\s+/).filter((t) => t.startsWith('@')).map((t) => t.slice(1)));
      return;
    }
    let m;
    if ((m = /^Feature:\s*(.*)$/.exec(line))) {
      if (out.feature !== null) out.errors.push({ line: n, rule: 'one-feature', message: 'more than one Feature' });
      out.feature = m[1].trim();
      out.tags = pendingTags;
      pendingTags = [];
      target = null;
      return;
    }
    if (/^Background:/.test(line)) {
      target = out.background;
      scenario = null;
      examples = null;
      seenFeatureBody = true;
      return;
    }
    if ((m = /^(Scenario Outline|Scenario Template|Scenario|Example):\s*(.*)$/.exec(line))) {
      scenario = { name: m[2].trim(), tags: pendingTags, outline: m[1] !== 'Scenario' && m[1] !== 'Example', steps: [], examples: [], line: n };
      pendingTags = [];
      out.scenarios.push(scenario);
      target = scenario.steps;
      examples = null;
      seenFeatureBody = true;
      return;
    }
    if (/^(Examples|Scenarios):/.test(line)) {
      if (!scenario) return out.errors.push({ line: n, rule: 'syntax', message: 'Examples outside a scenario' });
      examples = { header: null, rows: [], line: n };
      scenario.examples.push(examples);
      pendingTags = [];
      return;
    }
    if (line.startsWith('|')) {
      const cells = line.replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim());
      if (examples) {
        if (examples.header) examples.rows.push(cells);
        else examples.header = cells;
      } // else: a data table under a step, kept as part of the step
      return;
    }
    if ((m = STEP.exec(line))) {
      if (!target) return out.errors.push({ line: n, rule: 'syntax', message: 'step outside a Background or Scenario' });
      if (examples) return out.errors.push({ line: n, rule: 'syntax', message: 'step after Examples' });
      target.push({ keyword: m[1], text: m[2].trim(), line: n });
      return;
    }
    if (out.feature !== null && !seenFeatureBody) return; // free-text description under Feature
    out.errors.push({ line: n, rule: 'syntax', message: `cannot read this line: ${line}` });
  });
  if (out.feature === null) out.errors.push({ line: 1, rule: 'syntax', message: 'no Feature' });
  return out;
}

/** Given/When/Then kind of each step, And/But/* taking the kind of the step before. */
export function stepKinds(steps, start = null) {
  let kind = start;
  return steps.map((s) => {
    if (s.keyword === 'Given' || s.keyword === 'When' || s.keyword === 'Then') kind = s.keyword;
    return kind;
  });
}

const problem = (rule, message, where) => ({ rule, message, ...(where ? { where } : {}) });

/**
 * The ticket definition check. Pure: `closedIssues` is the set of dependency issue numbers that
 * are closed, or null when the state of dependencies was not looked up.
 * Returns { ok, ticket, inputHash, scenarios, problems }.
 */
export function validateDefinition({ ticket, body, featureText, featurePath, closedIssues, config }) {
  const problems = [];
  const t = parseTicket(body);
  const rules = config.ticket;

  for (const s of rules.requiredSections) {
    if (!t.sections[s]) problems.push(problem('ticket-section', `section "${s}" is missing or empty`));
  }
  if (t.criteria.length === 0) problems.push(problem('ticket-criteria', 'no "- [ ]" acceptance criteria'));
  normalize(body).split('\n').forEach((line, i) => {
    for (const marker of rules.unresolvedMarkers) {
      if (new RegExp(marker, 'i').test(line)) problems.push(problem('ticket-unresolved', `open point in the ticket: ${line.trim()}`, `ticket line ${i + 1}`));
    }
  });
  if (closedIssues === null) {
    if (t.dependsOn.length > 0) problems.push(problem('ticket-dependency-unknown', `dependencies not checked: ${t.dependsOn.map((d) => `#${d}`).join(', ')}`));
  } else {
    for (const d of t.dependsOn) {
      if (!closedIssues.includes(d)) problems.push(problem('ticket-dependency-open', `depends on #${d}, which is not closed`));
    }
  }

  let scenarios = [];
  if (featureText === null) {
    problems.push(problem('feature-missing', `no scenario file at ${featurePath}`));
  } else {
    const f = parseFeature(featureText);
    for (const e of f.errors) problems.push(problem(`feature-${e.rule}`, e.message, `${featurePath}:${e.line}`));
    if (!f.tags.includes(`ticket-${ticket}`)) problems.push(problem('feature-ticket-tag', `the Feature needs the tag @ticket-${ticket}`, featurePath));
    if (f.scenarios.length === 0) problems.push(problem('feature-empty', 'no scenarios', featurePath));
    const names = new Map();
    const ids = new Map();
    const covered = new Set();
    for (const e of f.exemptions) {
      if (e.criterion < 1 || e.criterion > t.criteria.length) problems.push(problem('feature-ac-range', `exemption for ac-${e.criterion}, but the ticket has ${t.criteria.length} criteria`, `${featurePath}:${e.line}`));
      else if (e.reason.length < 10) problems.push(problem('feature-exemption-reason', `exemption for ac-${e.criterion} needs a reason`, `${featurePath}:${e.line}`));
      else covered.add(e.criterion);
    }
    const givenFromBackground = stepKinds(f.background).some((k) => k === 'Given');
    const badBackground = stepKinds(f.background).filter((k) => k !== 'Given').length;
    if (badBackground > 0) problems.push(problem('feature-background', 'a Background holds Given steps only', featurePath));
    for (const sc of f.scenarios) {
      const where = `${featurePath}:${sc.line}`;
      if (!sc.name) problems.push(problem('scenario-name', 'scenario without a name', where));
      if (names.has(sc.name)) problems.push(problem('scenario-duplicate', `scenario name used twice: ${sc.name}`, where));
      names.set(sc.name, true);
      const idTags = sc.tags.filter((x) => new RegExp(`^scenario-${ticket}-\\d+$`).test(x));
      if (idTags.length !== 1) problems.push(problem('scenario-id', `needs exactly one tag @scenario-${ticket}-<number>`, where));
      for (const id of idTags) {
        if (ids.has(id)) problems.push(problem('scenario-id-duplicate', `@${id} is used twice`, where));
        ids.set(id, true);
      }
      const acs = sc.tags.map((x) => /^ac-(\d+)$/.exec(x)).filter(Boolean).map((m) => Number(m[1]));
      if (acs.length === 0) problems.push(problem('scenario-ac', 'needs at least one @ac-<number> tag naming the acceptance criterion it proves', where));
      for (const a of acs) {
        if (a < 1 || a > t.criteria.length) problems.push(problem('feature-ac-range', `@ac-${a}, but the ticket has ${t.criteria.length} criteria`, where));
        else covered.add(a);
      }
      const kinds = stepKinds(sc.steps, givenFromBackground ? 'Given' : null);
      if (kinds.includes(null)) problems.push(problem('scenario-step-kind', 'the first step must be Given, When or Then', where));
      const order = kinds.filter(Boolean).map((k) => ['Given', 'When', 'Then'].indexOf(k));
      if (order.some((v, i) => i > 0 && v < order[i - 1])) problems.push(problem('scenario-order', 'steps must go Given, then When, then Then', where));
      if (!givenFromBackground && !kinds.includes('Given')) problems.push(problem('scenario-given', 'no Given step', where));
      if (!kinds.includes('When')) problems.push(problem('scenario-when', 'no When step', where));
      if (!kinds.includes('Then')) problems.push(problem('scenario-then', 'no Then step', where));
      sc.steps.forEach((s, i) => {
        for (const w of rules.vagueStepWords) {
          if (new RegExp(`(^|[^\\w])${w}($|[^\\w])`, 'i').test(s.text)) problems.push(problem('step-vague', `"${w.replace(/\\/g, '')}" does not say what is checked: ${s.text}`, `${featurePath}:${s.line}`));
        }
        if (kinds[i] === 'Then' && /(^|\s)(or|either)(\s|$)/i.test(s.text)) problems.push(problem('step-ambiguous', `a Then step with "or" has two outcomes: ${s.text}`, `${featurePath}:${s.line}`));
      });
      const placeholders = new Set(sc.steps.flatMap((s) => [...s.text.matchAll(/<([^<>]+)>/g)].map((m) => m[1])));
      if (sc.outline) {
        if (sc.examples.length === 0) problems.push(problem('outline-examples', 'a Scenario Outline needs Examples', where));
        for (const ex of sc.examples) {
          const header = ex.header ?? [];
          if (ex.rows.length === 0) problems.push(problem('outline-examples', 'Examples without rows', `${featurePath}:${ex.line}`));
          if (ex.rows.some((r) => r.length !== header.length)) problems.push(problem('outline-examples', 'an Examples row has a different number of cells than the header', `${featurePath}:${ex.line}`));
          for (const p of placeholders) {
            if (!header.includes(p)) problems.push(problem('outline-placeholder', `<${p}> has no Examples column`, `${featurePath}:${ex.line}`));
          }
        }
      } else if (placeholders.size > 0) {
        problems.push(problem('outline-placeholder', 'placeholders need a Scenario Outline', where));
      }
    }
    t.criteria.forEach((c, i) => {
      if (!covered.has(i + 1)) problems.push(problem('criterion-uncovered', `acceptance criterion ${i + 1} has no scenario (@ac-${i + 1}): ${c}`));
    });
    scenarios = [...ids.keys()].sort((a, b) => Number(a.split('-').pop()) - Number(b.split('-').pop()));
  }

  problems.sort((a, b) => (a.rule + (a.where ?? '') + a.message).localeCompare(b.rule + (b.where ?? '') + b.message));
  return {
    ok: problems.length === 0,
    ticket: Number(ticket),
    inputHash: sha256(normalize(body) + '\u0000' + (featureText === null ? '' : normalize(featureText))),
    criteria: t.criteria.length,
    scenarios,
    problems,
  };
}

export function renderReport(r) {
  const lines = [`Ticket #${r.ticket}: ${r.ok ? 'READY' : 'NOT READY'} (${r.criteria} criteria, ${r.scenarios.length} scenarios, input ${r.inputHash.slice(0, 12)})`];
  for (const p of r.problems) lines.push(`- [${p.rule}] ${p.message}${p.where ? ` (${p.where})` : ''}`);
  return lines.join('\n');
}

/**
 * Java source with its comments blanked (`code`), and with comments and literals blanked (`bare`).
 * Comments and literals are read in one pass, because each can contain what looks like the other:
 * "https://x" is not a comment, and a quote inside a comment opens no string. Both results keep
 * every offset and line break of the source.
 */
export function blankJava(source) {
  const code = source.split('');
  const bare = source.split('');
  const blank = (chars, from, to) => {
    for (let k = from; k < to; k++) if (chars[k] !== '\n') chars[k] = ' ';
  };
  const n = source.length;
  for (let i = 0; i < n; ) {
    let end = -1;
    let comment = true;
    if (source.startsWith('//', i)) {
      end = source.indexOf('\n', i);
      if (end < 0) end = n;
    } else if (source.startsWith('/*', i)) {
      end = source.indexOf('*/', i + 2);
      end = end < 0 ? n : end + 2;
    } else if (source.startsWith('"""', i)) {
      comment = false;
      end = i + 3;
      while (end < n && !source.startsWith('"""', end)) end += source[end] === '\\' ? 2 : 1;
      end = Math.min(n, end + 3);
    } else if (source[i] === '"' || source[i] === "'") {
      comment = false;
      end = i + 1;
      while (end < n && source[end] !== source[i] && source[end] !== '\n') end += source[end] === '\\' ? 2 : 1;
      end = Math.min(n, end + 1);
    }
    if (end < 0) {
      i++;
      continue;
    }
    if (comment) blank(code, i, end);
    blank(bare, i, end);
    i = end;
  }
  return { code: code.join(''), bare: bare.join('') };
}

/** Java test source -> [{ method, tags }] for methods that carry a scenario tag (class-level tags count for every test). */
export function scenarioTestsInSource(source) {
  // `bare` has the literals blanked too: braces and parentheses inside a string must not count.
  const { code, bare } = blankJava(source);
  const tagRe = /@Tag\(\s*"(scenario-\d+-\d+)"\s*\)/g;
  const tagsOf = (text) => [...text.matchAll(tagRe)].map((m) => m[1]);
  const annotation = String.raw`(?:@\w+(?:\([^)]*\))?\s*)`;
  const classes = [];
  const classRe = new RegExp(String.raw`(${annotation}*)(?:(?:public|protected|private|static|final|abstract|sealed|non-sealed)\s+)*\b(?:class|record|interface|enum)\s+(\w+)`, 'g');
  for (const m of bare.matchAll(classRe)) {
    const open = bare.indexOf('{', m.index + m[0].length);
    if (open < 0) continue;
    let depth = 0;
    let close = open;
    for (; close < bare.length; close++) {
      if (bare[close] === '{') depth++;
      else if (bare[close] === '}' && --depth === 0) break;
    }
    classes.push({ name: m[2], open, close, tags: tagsOf(code.slice(m.index, m.index + m[1].length)) });
  }
  const out = [];
  const methodRe = new RegExp(String.raw`(${annotation}+)(?:(?:public|protected|private|static|final)\s+)*void\s+(\w+)\s*\(`, 'g');
  for (const m of bare.matchAll(methodRe)) {
    const annotations = code.slice(m.index, m.index + m[1].length);
    if (!/@(Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b/.test(annotations)) continue;
    const at = m.index + m[0].length;
    const chain = classes.filter((c) => c.open < at && at < c.close).sort((a, b) => a.open - b.open);
    const tags = [...new Set([...chain.flatMap((c) => c.tags), ...tagsOf(annotations)])];
    // The build reports a test under its display name when it has one, so it could not be matched by method.
    const renamed = /@DisplayName\b|@(ParameterizedTest|RepeatedTest)\([^)]*\bname\s*=/.test(annotations);
    // The build reports a test of a @Nested class under Outer$Nested, and siblings may share method names.
    const nested = chain.slice(1).map((c) => c.name).join('$');
    // First and last line of the test, annotations included: a compile error counts for it only when it is in there.
    const open = bare.indexOf('{', at);
    let end = open;
    for (let depth = 0; open >= 0 && end < bare.length; end++) {
      if (bare[end] === '{') depth++;
      else if (bare[end] === '}' && --depth === 0) break;
    }
    const lineOf = (offset) => bare.slice(0, offset).split('\n').length;
    const span = [lineOf(m.index), lineOf(open < 0 ? at : end)];
    if (tags.length > 0) out.push({ method: m[2], tags, disabled: /@Disabled\b/.test(annotations), renamed, nested, span });
  }
  return out;
}

export function javaClassName(path) {
  const m = /src\/(?:main|test|it)\/java\/(.+)\.java$/.exec(path);
  return m ? m[1].replaceAll('/', '.') : null;
}

const RANK = { passed: 0, skipped: 1, failed: 2 };
/** Several results for one test (parameterized runs, nested classes): the worst one counts. */
export const worstStatus = (a, b) => (a === undefined ? b : RANK[b] > RANK[a] ? b : a);

/** Is `file` the report of `className` or of one of its nested classes (Outer$Nested)? */
export const isReportOf = (file, className) => file === `TEST-${className}.xml` || (file.startsWith(`TEST-${className}$`) && file.endsWith('.xml'));

/** Production files whose current content is not the blessed one. Pure. */
export function guardViolations(blessed, current) {
  return Object.keys(current).filter((f) => current[f] !== blessed[f]).sort();
}

/** Surefire or failsafe XML -> [{ method, className, status }], status one of passed, failed, skipped. */
export function parseTestReport(xml) {
  const out = [];
  for (const m of xml.matchAll(/<testcase\b([^>]*?)(\/>|>([\s\S]*?)<\/testcase>)/g)) {
    const name = /\bname="([^"]*)"/.exec(m[1])?.[1] ?? '';
    const body = m[3] ?? '';
    const status = /<(failure|error)\b/.test(body) ? 'failed' : /<skipped\b/.test(body) ? 'skipped' : 'passed';
    out.push({ method: name.replace(/[\[(].*$/, '').trim(), className: /\bclassname="([^"]*)"/.exec(m[1])?.[1] ?? '', status });
  }
  return out;
}

/** `git diff -U0` text -> { path: Set(added or changed line numbers in the new file) }. */
export function changedLines(diff) {
  const out = {};
  let path = null;
  for (const line of diff.split('\n')) {
    let m;
    if ((m = /^\+\+\+ b\/(.+)$/.exec(line))) path = m[1];
    else if (/^\+\+\+ /.test(line)) path = null;
    else if (path && (m = /^@@ -\d+(?:,\d+)? \+(\d+)(?:,(\d+))? @@/.exec(line))) {
      const start = Number(m[1]);
      const count = m[2] === undefined ? 1 : Number(m[2]);
      out[path] ??= new Set();
      for (let i = 0; i < count; i++) out[path].add(start + i);
    }
  }
  return out;
}

const xmlText = (s) => s.replace(/&lt;/g, '<').replace(/&gt;/g, '>').replace(/&quot;/g, '"').replace(/&apos;/g, "'").replace(/&amp;/g, '&');

/** PIT mutations.xml -> [{ status, sourceFile, mutatedClass, mutatedMethod, methodDescription, lineNumber, mutator, description }]. */
export function parseMutations(xml) {
  const out = [];
  for (const m of xml.matchAll(/<mutation\b([^>]*)>([\s\S]*?)<\/mutation>/g)) {
    const field = (name) => xmlText(new RegExp(`<${name}>([\\s\\S]*?)</${name}>`).exec(m[2])?.[1] ?? '');
    out.push({
      status: /\bstatus=['"]([^'"]*)['"]/.exec(m[1])?.[1] ?? '',
      sourceFile: field('sourceFile'),
      mutatedClass: field('mutatedClass'),
      mutatedMethod: field('mutatedMethod'),
      methodDescription: field('methodDescription'),
      lineNumber: Number(field('lineNumber')),
      mutator: field('mutator'),
      index: field('index'),
      description: field('description'),
    });
  }
  return out;
}

/** The instruction index tells two mutations of the same kind in one method apart. */
export const mutantId = (m) => [m.mutatedClass, m.mutatedMethod, m.methodDescription, m.mutator, m.index, m.description].join('|');

/** Mutants no test noticed on the changed lines of the changed classes, minus the accepted ones. */
export function openMutants(mutations, targets, accepted = []) {
  const acceptedIds = new Set(accepted.map((a) => a.id));
  return mutations
    .filter((m) => m.status === 'SURVIVED' || m.status === 'NO_COVERAGE')
    .filter((m) => targets.some((t) => (m.mutatedClass === t.className || m.mutatedClass.startsWith(`${t.className}$`)) && t.lines.has(m.lineNumber)))
    .filter((m) => !acceptedIds.has(mutantId(m)))
    .sort((a, b) => (a.mutatedClass + String(a.lineNumber).padStart(6, '0') + a.mutator).localeCompare(b.mutatedClass + String(b.lineNumber).padStart(6, '0') + b.mutator));
}

/** What the reviewer must return. Anything else is treated as a failed review run. */
export function parseVerdict(text) {
  let v;
  try {
    v = typeof text === 'string' ? JSON.parse(text) : text;
  } catch {
    const m = /\{[\s\S]*\}/.exec(String(text));
    if (!m) return null;
    try {
      v = JSON.parse(m[0]);
    } catch {
      return null;
    }
  }
  if (!v || !Array.isArray(v.findings)) return null;
  const findings = [];
  for (const f of v.findings) {
    if (!f || typeof f.summary !== 'string' || !['must-fix', 'note'].includes(f.severity)) return null;
    findings.push({ severity: f.severity, file: String(f.file ?? ''), line: Number(f.line ?? 0), scenario: String(f.scenario ?? ''), summary: f.summary });
  }
  const mustFix = findings.filter((f) => f.severity === 'must-fix');
  return { pass: mustFix.length === 0, findings, mustFix };
}

/** May the agent run this shell command, given that it names a protected path? */
export function protectedCommandAllowed(command) {
  // A newline separates commands just like ';', so a second line could carry anything.
  if (/[\n\r]/.test(command)) return false;
  const c = command.trim();
  if (/[;&`]|\$\(|>|<\(/.test(c)) return false;
  const names = /^(cat|head|tail|wc|ls|grep|rg|sed|git (diff|log|status|show)|jq)\b/;
  // The name alone is not enough: some of these write or run programs when given the right option.
  const readOnly = {
    test: (p) => {
      if (!names.test(p)) return false;
      if (/^sed\b/.test(p)) return /^sed -n '?\d+(,\d+)?p'?( [\w.\/@+-]+)+$/.test(p);
      return !/(^|\s)(--output|--pre|--pre-glob|--hostname-bin|--ext-diff|--textconv)(=|\s|$)/.test(p);
    },
  };
  const harness = /^node (--test )?(\S*\/)?optimize\/scripts\/harness\/(harness\.test\.mjs|ticket\.mjs( (check|selfcheck)\b.*)?|gate\.mjs (start|red|green|review|status)\b.*|(mutation|conventions|risk)\.mjs\b.*)$/;
  return c.split('|').map((p) => p.trim()).every((p, i) => (i === 0 ? readOnly.test(p) || harness.test(p) : readOnly.test(p)));
}

// ---------- git, files, Maven ----------

export const loadConfig = () => JSON.parse(readFileSync(join(HERE, 'harness.config.json'), 'utf8'));

export function git(args, cwd, opts = {}) {
  return execFileSync('git', args, { cwd, encoding: 'utf8', maxBuffer: 256 * 1024 * 1024, stdio: ['ignore', 'pipe', 'pipe'], ...opts }).replace(/\n$/, '');
}

export const repoRoot = (cwd = process.cwd()) => git(['rev-parse', '--show-toplevel'], cwd);
export const stateDir = (root) => resolve(root, git(['rev-parse', '--git-dir'], root), 'optimize-harness');
/** Is this absolute path inside harness state, of this checkout or of any worktree? */
export const isHarnessState = (abs, dir) => abs === dir || abs.startsWith(`${dir}/`) || /[\\/]\.git[\\/](?:.*[\\/])?optimize-harness(?:[\\/]|$)/.test(abs);
export const statePath = (root) => join(stateDir(root), 'state.json');
export const maintenancePath = (root) => join(stateDir(root), 'maintenance');

export function readState(root) {
  const p = statePath(root);
  return existsSync(p) ? JSON.parse(readFileSync(p, 'utf8')) : { phase: 'none' };
}

export function writeState(root, state) {
  mkdirSync(stateDir(root), { recursive: true });
  writeFileSync(statePath(root), JSON.stringify(state, null, 2) + '\n');
}

export const featurePathFor = (ticket, config) => `${config.featureDir}/ticket-${ticket}.feature`;
export const readIfExists = (path) => (existsSync(path) ? readFileSync(path, 'utf8') : null);
export const relPath = (root, path) => relative(root, resolve(root, path)).replaceAll('\\', '/');

export function listFiles(dir) {
  if (!existsSync(dir)) return [];
  return readdirSync(dir, { recursive: true }).map((f) => join(dir, String(f))).filter((f) => statSync(f).isFile());
}

/** Content hash of every production file in scope that differs from `base` (tracked or untracked). */
export function productionSnapshot(root, base, config) {
  const changed = git(['diff', '--name-only', base], root).split('\n');
  const untracked = git(['ls-files', '--others', '--exclude-standard'], root).split('\n');
  const out = {};
  for (const f of [...new Set([...changed, ...untracked])].filter((f) => f && inScope(f, config) && isProduction(f, config)).sort()) {
    const content = readIfExists(join(root, f));
    out[f] = content === null ? 'deleted' : sha256(content);
  }
  return out;
}

/** Content hash of every in-scope file that differs from `base`, as one fingerprint: what a gate validated. */
export function inputsFingerprint(root, base, config) {
  const changed = git(['diff', '--name-only', base], root).split('\n');
  const untracked = git(['ls-files', '--others', '--exclude-standard'], root).split('\n');
  const out = {};
  for (const f of [...new Set([...changed, ...untracked])].filter((f) => f && inScope(f, config)).sort()) {
    const content = readIfExists(join(root, f));
    out[f] = content === null ? 'deleted' : sha256(content);
  }
  return sha256(JSON.stringify(out));
}

// ---------- production guard: content based, so it does not matter which tool wrote a file ----------

export const guardPath = (root) => join(stateDir(root), 'guard.json');

/** HEAD plus the content hash of every production file in scope with uncommitted changes. */
export function productionNow(root, config) {
  const dirty = {};
  const status = git(['status', '--porcelain=v1', '--untracked-files=all', '--no-renames', '--', ...config.scopePaths], root).split('\n');
  for (const line of status) {
    const f = line.slice(3).replace(/^"|"$/g, '');
    if (!f || !isProduction(f, config)) continue;
    const content = readIfExists(join(root, f));
    dirty[f] = content === null ? 'deleted' : sha256(content);
  }
  return { head: git(['rev-parse', 'HEAD'], root), dirty };
}

/** Records the current production state as the one that is allowed. */
export function blessProduction(root, config) {
  mkdirSync(stateDir(root), { recursive: true });
  writeFileSync(guardPath(root), JSON.stringify(productionNow(root, config), null, 2) + '\n');
}

/**
 * The commits made since HEAD was at `blessedHead`, as [before, after] pairs, from reflog entries
 * given newest first as { sha, subject }. Each commit is compared with the commit it replaced or
 * followed, so an amended commit counts although it does not descend from the blessed one. A
 * checkout, pull or rebase is not a change made here and yields no pair.
 */
export function commitsSince(entries, blessedHead) {
  const seen = entries.findIndex((e) => e.sha === blessedHead);
  const recent = seen < 0 ? entries : entries.slice(0, seen + 1);
  const pairs = [];
  for (let i = 0; i + 1 < recent.length; i++) {
    if (/^commit\b/.test(recent[i].subject)) pairs.push([recent[i + 1].sha, recent[i].sha]);
  }
  return pairs;
}

/**
 * Production files changed since the last blessed state: uncommitted ones, and ones a commit made
 * since then brought in with content that was never blessed. Returns [] and blesses when clean.
 */
export function productionChanges(root, config) {
  const blessed = existsSync(guardPath(root)) ? JSON.parse(readFileSync(guardPath(root), 'utf8')) : null;
  if (blessed === null) {
    blessProduction(root, config);
    return [];
  }
  const now = productionNow(root, config);
  const changed = new Set(guardViolations(blessed.dirty, now.dirty));
  if (now.head !== blessed.head) {
    const entries = git(['reflog', '-100', '--format=%H%x09%gs'], root).split('\n').filter(Boolean).map((l) => ({ sha: l.slice(0, l.indexOf('\t')), subject: l.slice(l.indexOf('\t') + 1) }));
    const files = commitsSince(entries, blessed.head).flatMap(([before, after]) => git(['diff', '--name-only', '--no-renames', before, after, '--', ...config.scopePaths], root).split('\n'));
    for (const f of new Set(files.filter((x) => x && isProduction(x, config)))) {
      const content = readIfExists(join(root, f));
      if ((content === null ? 'deleted' : sha256(content)) !== blessed.dirty[f]) changed.add(f);
    }
  }
  if (changed.size === 0) blessProduction(root, config);
  return [...changed].sort();
}

/**
 * Files in scope with uncommitted changes, with the hash of their content. Taken when a ticket
 * starts: what was already lying there unchanged is not the ticket's work.
 */
export function uncommittedSnapshot(root, config) {
  const out = {};
  const status = git(['status', '--porcelain=v1', '--untracked-files=all', '--no-renames', '--', ...config.scopePaths], root).split('\n');
  for (const line of status) {
    const f = line.slice(3).replace(/^"|"$/g, '');
    if (!f || !inScope(f, config)) continue;
    const content = readIfExists(join(root, f));
    out[f] = content === null ? 'deleted' : sha256(content);
  }
  return out;
}

/** Files of a start snapshot that still have the content they had then. */
export function untouchedSince(snapshot, current) {
  return Object.keys(snapshot ?? {}).filter((f) => current[f] === snapshot[f]).sort();
}

/** Module that owns a file: the nearest directory with a pom.xml that is not below src/. */
export function owningModule(root, file) {
  let dir = dirname(file);
  while (dir !== '.' && dir !== '/') {
    if (existsSync(join(root, dir, 'pom.xml')) && !`/${dir}/`.includes('/src/')) return dir;
    dir = dirname(dir);
  }
  return '.';
}

/** Every scenario-tagged test in scope: [{ file, module, className, method, tags, integration, disabled }]. */
export function findScenarioTests(root, config) {
  const out = [];
  const files = git(['ls-files', '--cached', '--others', '--exclude-standard', '--', ...config.scopePaths], root).split('\n');
  for (const file of files.filter((f) => f.endsWith('.java') && isTest(f, config)).sort()) {
    const source = readIfExists(join(root, file));
    if (source === null || !source.includes('"scenario-')) continue;
    for (const t of scenarioTestsInSource(source)) {
      const className = javaClassName(file);
      out.push({ file, module: owningModule(root, file), className, reportClass: t.nested ? `${className}$${t.nested}` : className, integration: /\/src\/it\/java\//.test(file), ...t });
    }
  }
  return out;
}

export function javaEnv(config) {
  const env = { ...process.env };
  const base = join(process.env.HOME ?? '', '.sdkman/candidates/java');
  if (existsSync(base)) {
    const pick = readdirSync(base).filter((d) => d.startsWith(`${config.test.java}.`)).sort().pop();
    if (pick) {
      env.JAVA_HOME = join(base, pick);
      env.PATH = `${join(base, pick, 'bin')}:${env.PATH}`;
    }
  }
  return env;
}

export function fill(template, values) {
  return template.map((part) => part.replace(/\{(\w+)\}/g, (_, k) => values[k] ?? ''));
}

/** Runs a command; returns { status, output }. Never throws on a non-zero exit. */
export function run(argv, { cwd, env, timeoutSeconds, input }) {
  const r = spawnSync(argv[0], argv.slice(1), { cwd, env, input, encoding: 'utf8', maxBuffer: 512 * 1024 * 1024, timeout: (timeoutSeconds ?? 600) * 1000 });
  return { status: r.status ?? 1, output: `${r.stdout ?? ''}${r.stderr ?? ''}`, error: r.error?.message ?? null, stdout: r.stdout ?? '' };
}

/** Repo-relative files that javac reported errors in, read from Maven output. */
export function compileErrors(output, root) {
  const errors = [];
  for (const m of output.matchAll(/^\[ERROR\] (\/[^\n:]+\.java):\[(\d+),\d+\]/gm)) {
    errors.push({ file: m[1].startsWith(`${root}/`) ? m[1].slice(root.length + 1) : m[1], line: Number(m[2]) });
  }
  return errors;
}

export const compileErrorFiles = (output, root) => [...new Set(compileErrors(output, root).map((e) => e.file))].sort();

/**
 * Runs the given scenario tests and reads their reports.
 * Returns { results: Map("class#method" -> status), compile: null | 'test' | 'main', logs }.
 */
export function runScenarioTests(root, tests, config) {
  const results = new Map();
  let compile = null;
  const errorFiles = new Set();
  const errors = [];
  const logs = [];
  const groups = new Map();
  for (const t of tests) {
    const key = `${t.module}|${t.integration ? 'integration' : 'unit'}`;
    if (!groups.has(key)) groups.set(key, new Set());
    groups.get(key).add(t.className);
  }
  for (const [key, classes] of [...groups.entries()].sort()) {
    const [module, kind] = key.split('|');
    const reportDir = join(root, module, 'target', kind === 'integration' ? 'failsafe-reports' : 'surefire-reports');
    const reportsOf = (c) => (existsSync(reportDir) ? readdirSync(reportDir).filter((f) => isReportOf(f, c)) : []);
    for (const c of classes) for (const f of reportsOf(c)) rmSync(join(reportDir, f), { force: true });
    const argv = fill(config.test[kind], { module, classes: [...classes].map((c) => c.split('.').pop()).sort().join(',') });
    const r = run(argv, { cwd: root, env: javaEnv(config), timeoutSeconds: config.test.timeoutSeconds });
    logs.push({ module, kind, command: argv.join(' '), status: r.status, tail: r.output.split('\n').filter((l) => /ERROR|FAIL|Tests run/.test(l)).slice(-40).join('\n') });
    let sawReport = false;
    for (const c of classes) {
      for (const f of reportsOf(c)) {
        sawReport = true;
        const fileClass = f.slice('TEST-'.length, -'.xml'.length);
        for (const tc of parseTestReport(readFileSync(join(reportDir, f), 'utf8'))) {
          // Results stay with the class that declares the test; only repeated runs of one test are merged.
          const owner = tc.className === c || tc.className.startsWith(`${c}$`) ? tc.className : fileClass;
          results.set(`${owner}#${tc.method}`, worstStatus(results.get(`${owner}#${tc.method}`), tc.status));
        }
      }
    }
    if (r.status !== 0 && !sawReport) {
      for (const e of compileErrors(r.output, root)) {
        errorFiles.add(e.file);
        errors.push(e);
      }
      if (/COMPILATION ERROR/.test(r.output)) compile = /maven-compiler-plugin:[^:]+:testCompile/.test(r.output) && compile !== 'main' ? 'test' : 'main';
      else compile = compile ?? 'unknown';
    }
  }
  return { results, compile, errorFiles: [...errorFiles].sort(), errors, logs };
}
