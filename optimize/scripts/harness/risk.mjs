#!/usr/bin/env node
/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
// Risk band of a pull request: low, medium or high, with the facts behind it. It blocks nothing
// and judges nothing: every reason is a measurement a reviewer can re-check. Weights, thresholds
// and sensitive paths are in risk.config.json.
//
//   node optimize/scripts/harness/risk.mjs                    origin/main...HEAD, Markdown
//   node optimize/scripts/harness/risk.mjs --base <ref> [--json]
//
// Evidence from the delivery harness (scenario tests, review rounds, mutants) is used when it
// exists for the checked-out commit, and reported as "not measured" when it does not.
// Exit 0 always, 3 when it could not run.

import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { git, inputsFingerprint, loadConfig, owningModule, readIfExists, readState, repoRoot, stateDir } from './lib.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));
export const loadRiskConfig = () => JSON.parse(readFileSync(join(HERE, 'risk.config.json'), 'utf8'));

const stepPoints = (value, steps) => steps.reduce((p, [over, points]) => (value > over ? points : p), 0);
const sample = (list, n = 5) => (list.length <= n ? list.join(', ') : `${list.slice(0, n).join(', ')} and ${list.length - n} more`);

/** Pure: facts + config -> { band, score, factors: [{ group, factor, points, evidence }] }. */
export function score(facts, config) {
  const p = config.points;
  const factors = [];
  const add = (group, factor, points, evidence) => factors.push({ group, factor, points, evidence });

  add('Reach', 'Files changed', stepPoints(facts.files.length, p.filesOver), `${facts.files.length} file(s)`);
  add('Reach', 'Production lines changed', stepPoints(facts.productionLines, p.productionLinesOver), `${facts.productionLines} line(s) added or removed in production code`);
  add('Reach', 'Modules touched', facts.modules.length > 1 ? p.moreThanOneModule : 0, facts.modules.length ? sample(facts.modules) : 'none');
  add('Reach', 'Outside Optimize', facts.outsideScope.length ? p.outsideScope : 0, facts.outsideScope.length ? sample(facts.outsideScope) : 'nothing');

  let alwaysHigh = false;
  for (const s of config.sensitive) {
    const hits = facts.files.filter((f) => new RegExp(s.pattern).test(f));
    if (hits.length && s.alwaysHigh) alwaysHigh = true;
    add('Sensitive areas', s.area, hits.length ? p.sensitiveArea : 0, hits.length ? `${sample(hits)}${s.alwaysHigh ? ' (always needs a person)' : ''}` : 'not touched');
  }

  const noTests = facts.productionFiles.length > 0 && facts.testFiles.length === 0;
  add('Evidence', 'Tests with the change', noTests ? p.productionWithoutTests : 0, facts.productionFiles.length === 0 ? 'no production code changed' : `${facts.testFiles.length} test file(s) changed for ${facts.productionFiles.length} production file(s)`);
  add('Evidence', 'Tests deleted', facts.testsDeleted.length ? p.testsDeleted : 0, facts.testsDeleted.length ? sample(facts.testsDeleted) : 'none');
  add('Evidence', 'Tests weakened', facts.testsWeakened.length ? p.testsWeakened : 0, facts.testsWeakened.length ? sample(facts.testsWeakened.map((w) => `${w.file} (${w.why})`)) : 'none');
  if (facts.scenarios) {
    const { passing, total, ticket } = facts.scenarios;
    add('Evidence', 'Scenarios with a passing test', passing < total ? p.scenariosNotAllPassing : 0, `${passing} of ${total} for ticket #${ticket}`);
  } else {
    add('Evidence', 'Scenarios with a passing test', 0, 'not measured: no harness ticket for this commit');
  }
  if (facts.mutation) {
    const n = facts.mutation.open + facts.mutation.untested;
    add('Evidence', 'Mutants on changed lines', n ? p.mutantsOpen : 0, `${facts.mutation.total} mutant(s), ${facts.mutation.open} not noticed by a test, ${facts.mutation.untested} changed class(es) without a unit test`);
  } else {
    const needed = facts.mutationApplies;
    add('Evidence', 'Mutants on changed lines', needed ? p.mutationNotMeasured : 0, needed ? 'not measured for this commit: run mutation.mjs' : 'no Java production code in scope changed');
  }

  if (facts.review) {
    add('Process', 'Review fix rounds used', facts.review.fixRounds > 0 ? p.fixRoundUsed : 0, `${facts.review.fixRounds}`);
    add('Process', 'Review findings still open', facts.review.open > 0 ? p.findingsOpen : 0, facts.review.open > 0 ? `${facts.review.open} must-fix finding(s)${facts.review.escalated ? ', handed back to a person' : ''}` : 'none');
  } else {
    add('Process', 'Agent review', 0, 'not measured: no harness review for this commit');
  }
  add('Process', 'New dependencies', facts.newDependencies.length ? p.newDependency : 0, facts.newDependencies.length ? sample(facts.newDependencies) : 'none');

  const total = factors.reduce((sum, f) => sum + f.points, 0);
  const band = alwaysHigh || total >= config.bands.highFrom ? 'high' : total >= config.bands.mediumFrom ? 'medium' : 'low';
  return { band, score: total, alwaysHigh, factors };
}

export function render(result, config) {
  const flagged = result.factors.filter((f) => f.points > 0);
  const lines = [
    `## Risk band: ${result.band.toUpperCase()}`,
    '',
    `Expected review: ${config.review[result.band]}. Score ${result.score} (medium from ${config.bands.mediumFrom}, high from ${config.bands.highFrom})${result.alwaysHigh ? '; high because a path that always needs a person is touched' : ''}. This does not block the pull request.`,
    '',
    flagged.length ? '**Look here first**' : '**Nothing flagged.**',
    ...flagged.map((f) => `- ${f.factor} (+${f.points}): ${f.evidence}`),
    '',
    '| Group | Factor | Points | Evidence |',
    '|---|---|---|---|',
    ...result.factors.map((f) => `| ${f.group} | ${f.factor} | ${f.points} | ${f.evidence.replace(/\|/g, '\\|')} |`),
    '',
    'Every row is measured from the diff or from a tool report, none is a judgement. Disagree with the band? Say so in a review comment, that is how the weights get tuned.',
  ];
  return lines.join('\n');
}

const count = (text, re) => (text.match(re) ?? []).length;

/** Reads the facts from git and from harness state. */
export function collectFacts(root, base, config) {
  const range = `${base}...HEAD`;
  const head = git(['rev-parse', 'HEAD'], root).trim();
  const status = git(['diff', '--name-status', '--no-renames', range], root).split('\n').filter(Boolean).map((l) => l.split('\t'));
  const files = status.map(([, f]) => f).sort();
  const isTest = (f) => new RegExp(config.testPattern).test(f);
  const isProd = (f) => new RegExp(config.productionPattern).test(f) && !isTest(f);
  const inScope = (f) => config.scopePaths.some((s) => f.startsWith(s));
  const live = status.filter(([s]) => s !== 'D').map(([, f]) => f);
  const productionFiles = files.filter(isProd);
  let productionLines = 0;
  for (const l of git(['diff', '--numstat', '--no-renames', range], root).split('\n').filter(Boolean)) {
    const [a, d, f] = l.split('\t');
    if (isProd(f) && a !== '-') productionLines += Number(a) + Number(d);
  }
  const modules = [...new Set(live.filter((f) => /\/src\//.test(f)).map((f) => owningModule(root, f)))].sort();
  const testsWeakened = [];
  for (const f of live.filter(isTest)) {
    const d = git(['diff', '-U0', range, '--', f], root);
    const removed = count(d, /^-\s*@(Test|ParameterizedTest|RepeatedTest|TestFactory)\b/gm) + count(d, /^-\s*(it|test)\(/gm);
    const added = count(d, /^\+\s*@(Test|ParameterizedTest|RepeatedTest|TestFactory)\b/gm) + count(d, /^\+\s*(it|test)\(/gm);
    const disabled = count(d, /^\+\s*@Disabled\b/gm) + count(d, /^\+\s*(it|test|describe)\.skip\(/gm);
    if (disabled > 0) testsWeakened.push({ file: f, why: `${disabled} test(s) disabled` });
    else if (removed > added) testsWeakened.push({ file: f, why: `${removed - added} fewer test(s)` });
  }
  const newDependencies = [];
  for (const f of live.filter((x) => /(^|\/)(pom\.xml|package\.json|build\.gradle\.kts)$/.test(x))) {
    const d = git(['diff', '-U0', range, '--', f], root);
    const delta = f.endsWith('pom.xml')
      ? count(d, /^\+\s*<dependency>/gm) - count(d, /^-\s*<dependency>/gm)
      : f.endsWith('package.json')
        ? count(d, /^\+\s*"[^"]+":\s*"[\^~]?\d/gm) - count(d, /^-\s*"[^"]+":\s*"[\^~]?\d/gm)
        : count(d, /^\+\s*(implementation|api|testImplementation|runtimeOnly)\(/gm) - count(d, /^-\s*(implementation|api|testImplementation|runtimeOnly)\(/gm);
    if (delta > 0) newDependencies.push(`${f} (+${delta})`);
  }
  const facts = {
    files,
    productionFiles,
    productionLines,
    testFiles: live.filter(isTest),
    modules,
    outsideScope: files.filter((f) => !inScope(f)),
    testsDeleted: status.filter(([s, f]) => s === 'D' && isTest(f)).map(([, f]) => f),
    testsWeakened,
    newDependencies,
    mutationApplies: productionFiles.some((f) => inScope(f) && f.endsWith('.java')),
    scenarios: null,
    review: null,
    mutation: null,
  };
  const state = readState(root);
  const harnessConfig = loadConfig();
  // Harness evidence counts only for exactly the content the gates validated.
  let current = null;
  try {
    current = state.validated ? inputsFingerprint(root, state.startHead, harnessConfig) : null;
  } catch {
    current = null;
  }
  if (state.ticket && state.validated && current === state.validated.fingerprint) {
    const total = state.scenarios.length;
    facts.scenarios = { ticket: state.ticket, total, passing: total };
    const last = state.reviews.at(-1);
    if (last || state.phase === 'escalated') {
      facts.review = { fixRounds: state.fixRounds, open: last && !last.pass ? last.findings.filter((f) => f.severity === 'must-fix').length : 0, escalated: state.phase === 'escalated' };
    }
  }
  const mutation = readIfExists(join(stateDir(root), 'mutation-last.json'));
  if (mutation) {
    const m = JSON.parse(mutation);
    // A run against a narrower base, or on content that changed since, says nothing about this diff.
    let same = false;
    try {
      const baseSha = git(['merge-base', base, 'HEAD'], root).trim();
      same = m.head === head && m.baseSha === baseSha && m.fingerprint === inputsFingerprint(root, baseSha, harnessConfig);
    } catch {
      same = false;
    }
    if (same) facts.mutation = { total: m.mutantsOnChangedLines, open: m.open.length, untested: m.untested.length };
  }
  return facts;
}

function main(argv) {
  const config = loadRiskConfig();
  const root = repoRoot();
  const baseAt = argv.indexOf('--base');
  const result = score(collectFacts(root, baseAt >= 0 ? argv[baseAt + 1] : config.base, config), config);
  console.log(argv.includes('--json') ? JSON.stringify(result, null, 2) : render(result, config));
  return 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    process.exit(main(process.argv.slice(2)));
  } catch (e) {
    console.error(`risk score could not run: ${e.message}`);
    process.exit(3);
  }
}
