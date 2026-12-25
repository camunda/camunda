#!/usr/bin/env node
/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
// The delivery gate for one Optimize ticket: a state machine kept in <git dir>/optimize-harness.
//
//   none -> start -> red -> green -> review -> done
//                            ^         |
//                            +- findings (at most review.maxFixRounds times), then escalated
//
//   gate.mjs start <ticket>   the ticket definition must be READY (ticket.mjs); freezes the scenarios
//   gate.mjs red              every scenario has a tagged test, and each of them fails
//   gate.mjs green            every scenario test passes, none was removed or disabled
//   gate.mjs review           a reviewer with a fresh context reads the diff against the scenarios
//   gate.mjs status
//   gate.mjs resume | abort | maintenance on|off     for a person, in a terminal; agents are blocked
//
// Exit codes: 0 the gate passed. 1 not yet, keep working. 2 stop and hand back to a person.
// 3 the gate itself could not run. The hooks in hook.mjs call the same functions.

import { existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { blessProduction, featurePathFor, findScenarioTests, inputsFingerprint, git, inScope, loadConfig, maintenancePath, normalize, parseVerdict, productionSnapshot, readIfExists, readState, repoRoot, run, runScenarioTests, sha256, stateDir, uncommittedSnapshot, untouchedSince, writeState } from './lib.mjs';
import { checkTicket } from './ticket.mjs';

const out = (code, message) => ({ code, message });
const key = (t) => `${t.reportClass ?? t.className}#${t.method}`;

function frozenFeatureProblem(root, state, config) {
  const now = readIfExists(join(root, featurePathFor(state.ticket, config)));
  return now !== null && sha256(normalize(now)) === state.featureHash ? null : `the scenario file of #${state.ticket} changed after the ticket was started. Scenarios are frozen: a person changes them and runs "gate.mjs abort", then the ticket starts again.`;
}

export function start(root, ticket, opts = {}) {
  const config = loadConfig();
  const state = readState(root);
  if (!['none', 'done'].includes(state.phase)) return out(1, `ticket #${state.ticket} is still in phase "${state.phase}". Finish it, or a person runs "gate.mjs abort".`);
  const { report, body, featureText } = checkTicket(root, ticket, opts);
  if (!report.ok) return out(1, `Ticket #${ticket} is not ready, so it cannot be started:\n${report.problems.map((p) => `- [${p.rule}] ${p.message}${p.where ? ` (${p.where})` : ''}`).join('\n')}`);
  const head = git(['rev-parse', 'HEAD'], root);
  writeState(root, {
    ticket: Number(ticket),
    phase: 'red',
    startHead: head,
    inputHash: report.inputHash,
    featureHash: sha256(normalize(featureText)),
    scenarios: report.scenarios,
    ticketBody: body,
    productionAtStart: productionSnapshot(root, head, config),
    uncommittedAtStart: uncommittedSnapshot(root, config),
    fixRounds: 0,
    stopBlocks: 0,
    reviews: [],
  });
  blessProduction(root, config);
  return out(0, `Ticket #${ticket} started, phase red. Write one failing test per scenario, tagged @Tag("<scenario>"), for: ${report.scenarios.join(', ')}. Production code is blocked until "gate.mjs red" passes.`);
}

/** Scenario -> tagged tests, with the problems that make the mapping unusable. */
function scenarioTests(root, state, config) {
  const tests = findScenarioTests(root, config).filter((t) => t.tags.some((tag) => state.scenarios.includes(tag)));
  const problems = [];
  for (const s of state.scenarios) {
    const mine = tests.filter((t) => t.tags.includes(s));
    if (mine.length === 0) problems.push(`no test is tagged @Tag("${s}")`);
    else if (mine.every((t) => t.disabled)) problems.push(`every test of ${s} is @Disabled`);
  }
  for (const t of tests.filter((x) => x.renamed)) {
    problems.push(`${key(t)} sets @DisplayName or a custom name = "...": the test report then carries that name and the result cannot be matched to the method. Remove it from scenario tests.`);
  }
  return { tests, problems };
}

export function red(root) {
  const config = loadConfig();
  const state = readState(root);
  if (state.phase !== 'red') return out(1, `phase is "${state.phase}", not red`);
  const frozen = frozenFeatureProblem(root, state, config);
  if (frozen) return out(2, frozen);
  const nowProd = JSON.stringify(productionSnapshot(root, state.startHead, config));
  if (nowProd !== JSON.stringify(state.productionAtStart)) return out(1, 'production code changed before the tests failed. Undo the production change, write the failing tests first.');
  const { tests, problems } = scenarioTests(root, state, config);
  if (problems.length > 0) return out(1, `Not red yet:\n${problems.map((p) => `- ${p}`).join('\n')}`);
  const active = tests.filter((t) => !t.disabled);
  const r = runScenarioTests(root, active, config);
  if (r.compile === 'main' || r.compile === 'unknown') return out(1, `the build failed before any scenario test ran, and not in test compilation:\n${r.logs.map((l) => l.tail).join('\n')}`);
  let kind = 'assertion';
  if (r.compile === 'test') {
    kind = 'compile';
    const testFiles = new Set(active.map((t) => t.file));
    const elsewhere = r.errorFiles.filter((f) => !testFiles.has(f));
    if (elsewhere.length > 0) return out(1, `Not red yet: compilation fails outside the scenario tests, fix that first:\n${elsewhere.map((f) => `- ${f}`).join('\n')}`);
    // An error somewhere in the file is not evidence for every test in it: it has to be inside the test.
    const broken = (t) => r.errors.some((e) => e.file === t.file && e.line >= t.span[0] && e.line <= t.span[1]);
    const quiet = state.scenarios.filter((s) => !active.some((t) => t.tags.includes(s) && broken(t)));
    if (quiet.length > 0) return out(1, `Not red yet: the build stops at test compilation, but no compile error is inside a test of:\n${quiet.map((s) => `- ${s}`).join('\n')}`);
  } else {
    const notFailing = state.scenarios.filter((s) => !active.some((t) => t.tags.includes(s) && r.results.get(key(t)) === 'failed'));
    if (notFailing.length > 0) return out(1, `Not red yet: these scenarios have no failing test, so their tests prove nothing yet:\n${notFailing.map((s) => `- ${s}: ${active.filter((t) => t.tags.includes(s)).map((t) => `${key(t)} ${r.results.get(key(t)) ?? 'did not run'}`).join(', ')}`).join('\n')}`);
  }
  writeState(root, { ...state, phase: 'green', red: { kind, tests: active.map((t) => ({ test: key(t), tags: t.tags })) } });
  return out(0, `Red confirmed (${kind === 'compile' ? 'the tests do not compile yet against the missing production code' : 'every scenario has a failing test'}). Phase green: implement until "gate.mjs green" passes.`);
}

export function green(root) {
  const config = loadConfig();
  const state = readState(root);
  if (state.phase !== 'green') return out(1, `phase is "${state.phase}", not green`);
  const frozen = frozenFeatureProblem(root, state, config);
  if (frozen) return out(2, frozen);
  // Taken before the tests are found and run: what is validated is the content the build started from.
  const fingerprint = inputsFingerprint(root, state.startHead, config);
  const { tests, problems } = scenarioTests(root, state, config);
  for (const t of state.red.tests) {
    const now = tests.find((x) => key(x) === t.test);
    const lost = t.tags.filter((tag) => state.scenarios.includes(tag) && !(now?.tags ?? []).includes(tag));
    if (!now) problems.push(`the test ${t.test} that failed in the red phase is gone or lost its scenario tag`);
    else if (lost.length > 0) problems.push(`the test ${t.test} no longer carries ${lost.join(', ')}, which it proved in the red phase`);
  }
  for (const t of tests.filter((x) => x.disabled)) problems.push(`${key(t)} is @Disabled`);
  if (problems.length > 0) return out(1, `Not green:\n${problems.map((p) => `- ${p}`).join('\n')}`);
  const r = runScenarioTests(root, tests, config);
  if (r.compile) return out(1, `Not green: the build fails.\n${r.logs.map((l) => l.tail).join('\n')}`);
  const bad = tests.filter((t) => r.results.get(key(t)) !== 'passed').map((t) => `- ${key(t)}: ${r.results.get(key(t)) ?? 'did not run'}`);
  if (bad.length > 0) return out(1, `Not green:\n${bad.join('\n')}\n${r.logs.map((l) => l.tail).join('\n')}`);
  // A report can exist while the build still failed: another test of the class, or a later goal.
  const failedRuns = r.logs.filter((l) => l.status !== 0);
  if (failedRuns.length > 0) return out(1, `Not green: the scenario tests pass, but the build did not:\n${failedRuns.map((l) => `- ${l.command} (exit ${l.status})\n${l.tail}`).join('\n')}`);
  // What was just validated. Review and the risk score only count it for exactly this content.
  if (inputsFingerprint(root, state.startHead, config) !== fingerprint) return out(1, 'Not green: files changed while the scenario tests were running, so the result does not cover them. Run "gate.mjs green" again.');
  const validated = { fingerprint, tests: tests.length };
  writeState(root, { ...state, phase: 'review', stopBlocks: 0, validated });
  blessProduction(root, config);
  return out(0, `Green: ${tests.length} scenario tests pass. Phase review.`);
}

/**
 * The reviewer is a separate Claude Code run with its own login. Variables that tie a
 * process to the session that started it (proxy URL, session ids) must not leak into it.
 */
export function reviewerEnv(env = process.env) {
  const out = {};
  for (const [k, v] of Object.entries(env)) {
    if (/^(CLAUDE_CODE_|CLAUDE_AGENT_SDK_|CLAUDECODE$|CLAUDE_PID$|CLAUDE_EFFORT$|ANTHROPIC_BASE_URL$)/.test(k)) continue;
    out[k] = v;
  }
  return { ...out, OPTIMIZE_HARNESS_REVIEWER: '1' };
}

const VERDICT_SCHEMA = {
  type: 'object',
  required: ['findings'],
  additionalProperties: false,
  properties: {
    findings: {
      type: 'array',
      items: {
        type: 'object',
        required: ['severity', 'summary'],
        additionalProperties: false,
        properties: { severity: { enum: ['must-fix', 'note'] }, file: { type: 'string' }, line: { type: 'integer' }, scenario: { type: 'string' }, summary: { type: 'string' } },
      },
    },
  },
};

/** Design principles a tool cannot check; the reviewer applies them. One list, in conventions.config.json. */
function principles() {
  return JSON.parse(readFileSync(join(dirname(fileURLToPath(import.meta.url)), 'conventions.config.json'), 'utf8')).principles;
}

function reviewPrompt(root, state, config) {
  const scope = config.scopePaths;
  // The reviewer judges the ticket's work: not the harness, and not what was already lying
  // uncommitted and unchanged when the ticket started.
  const notTheTicket = [...config.protectedPaths.map((p) => p.replace(/\/+$/, '')), ...untouchedSince(state.uncommittedAtStart, uncommittedSnapshot(root, config))];
  const diff = git(['diff', state.startHead, '--', ...scope, ...notTheTicket.map((p) => `:(exclude,literal)${p}`)], root);
  const untracked = git(['ls-files', '--others', '--exclude-standard', '--', ...scope], root).split('\n').filter((f) => f && inScope(f, config) && !f.startsWith(config.featureDir) && !f.startsWith('optimize/scripts/') && !notTheTicket.includes(f));
  const added = untracked.map((f) => `--- new file: ${f}\n${readIfExists(join(root, f)) ?? ''}`).join('\n');
  return [
    `You are reviewing the implementation of ticket #${state.ticket} in the Optimize module. You did not write it.`,
    'Judge the change against the scenarios and the ticket only. Read files in the repository when the diff is not enough.',
    'Report a finding as "must-fix" when a scenario is not implemented as written, a test does not check what its scenario states, behaviour changed that no scenario covers, an access check got weaker, Elasticsearch and OpenSearch behave differently, or the change breaks a rule in optimize/AGENTS.md or .claude/rules/optimize/. Everything else is a "note". Do not report style that the formatter owns. No findings is a valid answer.',
    `Also check these design principles on the changed code. They are judgement, so report a breach as a "note" that starts with "judgement:", and as "must-fix" only when it makes a scenario wrong:\n${principles().map((x) => `- ${x}`).join('\n')}`,
    'Answer with JSON only: {"findings":[{"severity":"must-fix"|"note","file":"path","line":1,"scenario":"scenario-<ticket>-<k> or empty","summary":"one sentence"}]}',
    '', '## Ticket', state.ticketBody, '', '## Scenarios (frozen)', readIfExists(join(root, featurePathFor(state.ticket, config))) ?? '', '', '## Change', diff, added,
  ].join('\n');
}

export function review(root) {
  const config = loadConfig();
  const state = readState(root);
  if (state.phase !== 'review') return out(1, `phase is "${state.phase}", not review`);
  const stale = () => inputsFingerprint(root, state.startHead, config) !== state.validated?.fingerprint;
  const backToGreen = () => {
    writeState(root, { ...state, phase: 'green', validated: undefined });
    return out(1, `Files changed after the scenario tests last passed, so that result no longer covers them. Phase green again: run "gate.mjs green". This did not use a fix round.`);
  };
  if (stale()) return backToGreen();
  const round = state.reviews.length + 1;
  // The reviewer starts with the repository's rules and three read-only tools, without the
  // connectors and skills of whoever runs it: those can fill its context before it reads a line.
  const argv = [...config.review.command, '--json-schema', JSON.stringify(VERDICT_SCHEMA), '--tools', 'Read,Grep,Glob', '--strict-mcp-config', '--disable-slash-commands'];
  const r = run(argv, { cwd: root, env: reviewerEnv(), timeoutSeconds: config.review.timeoutSeconds, input: reviewPrompt(root, state, config) });
  let verdict = null;
  try {
    const parsed = JSON.parse(r.stdout);
    verdict = parseVerdict(parsed.structured_output ?? parsed.result ?? parsed);
  } catch {
    verdict = parseVerdict(r.stdout);
  }
  mkdirSync(stateDir(root), { recursive: true });
  writeFileSync(join(stateDir(root), `review-${state.ticket}-${round}.json`), JSON.stringify({ round, status: r.status, verdict, raw: verdict && r.status === 0 ? undefined : r.output.slice(-4000) }, null, 2) + '\n');
  // A verdict printed by a run that failed is not a verdict: the reviewer may have stopped half way.
  if (verdict === null || r.status !== 0) {
    writeState(root, { ...state, phase: 'escalated', escalation: r.status !== 0 ? `the reviewer exited with status ${r.status}` : 'the reviewer did not return a verdict' });
    return out(2, `HAND BACK TO A PERSON: the reviewer could not be run, failed (exit ${r.status}) or returned no verdict (round ${round}). Do not change code. Tell the user; the raw output is in ${join(stateDir(root), `review-${state.ticket}-${round}.json`)}.`);
  }
  if (stale()) return backToGreen(); // changed while the reviewer was reading
  const reviews = [...state.reviews, { round, pass: verdict.pass, findings: verdict.findings }];
  const list = verdict.mustFix.map((f) => `- ${f.file}${f.line ? `:${f.line}` : ''}${f.scenario ? ` [${f.scenario}]` : ''} ${f.summary}`).join('\n');
  if (verdict.pass) {
    writeState(root, { ...state, phase: 'done', reviews });
    return out(0, `Review passed in round ${round}. Ticket #${state.ticket} is done: every scenario test passes and the reviewer has no must-fix finding.${verdict.findings.length ? `\nNotes:\n${verdict.findings.map((f) => `- ${f.file} ${f.summary}`).join('\n')}` : ''}`);
  }
  if (state.fixRounds < config.review.maxFixRounds) {
    writeState(root, { ...state, phase: 'green', fixRounds: state.fixRounds + 1, reviews, validated: undefined });
    return out(1, `Review round ${round} found ${verdict.mustFix.length} must-fix finding(s). Fix round ${state.fixRounds + 1} of ${config.review.maxFixRounds}: fix them, keep the scenario tests passing, then stop again.\n${list}`);
  }
  writeState(root, { ...state, phase: 'escalated', reviews, escalation: `review still has must-fix findings after ${config.review.maxFixRounds} fix rounds` });
  return out(2, `HAND BACK TO A PERSON: the review still has must-fix findings after ${config.review.maxFixRounds} fix rounds. Do not change code. Report these findings to the user and stop.\n${list}`);
}

export function status(root) {
  const s = readState(root);
  if (s.phase === 'none') return out(0, 'No ticket is active. Production code under optimize/ is blocked for agents until "gate.mjs start <ticket>" passes.');
  return out(0, `Ticket #${s.ticket}: phase ${s.phase}, ${s.scenarios.length} scenarios, fix rounds used ${s.fixRounds}, reviews ${s.reviews.length}${s.escalation ? `, escalated: ${s.escalation}` : ''}${existsSync(maintenancePath(root)) ? ', MAINTENANCE MODE ON (hooks do not enforce)' : ''}`);
}

function human(root, command, arg) {
  const s = readState(root);
  if (command === 'abort') {
    writeState(root, { phase: 'none' });
    return out(0, `Ticket ${s.ticket ? `#${s.ticket}` : ''} aborted. No ticket is active.`);
  }
  if (command === 'resume') {
    if (s.phase !== 'escalated') return out(1, `nothing to resume: phase is "${s.phase}"`);
    writeState(root, { ...s, phase: 'green', fixRounds: 0, stopBlocks: 0, escalation: undefined });
    return out(0, `Ticket #${s.ticket} resumed in phase green with ${loadConfig().review.maxFixRounds} new fix rounds.`);
  }
  if (command === 'accept') {
    blessProduction(root, loadConfig());
    return out(0, 'Accepted: the production code as it is now is the allowed state.');
  }
  mkdirSync(stateDir(root), { recursive: true });
  if (arg === 'on') writeFileSync(maintenancePath(root), 'on\n');
  else rmSync(maintenancePath(root), { force: true });
  return out(0, `Maintenance mode ${arg === 'on' ? 'on: the hooks do not enforce anything' : 'off: the hooks enforce again'}.`);
}

function main(argv) {
  const [command, arg, ...rest] = argv;
  const root = repoRoot();
  let r;
  // A started ticket is checked against the issue on GitHub, never against a local copy of it:
  // a copy can leave out the open points or dependencies that make the real ticket not ready.
  if (command === 'start' && rest.includes('--body-file')) r = out(3, 'gate.mjs start reads the issue from GitHub and takes no --body-file. To check a draft offline, use: ticket.mjs check <ticket> --body-file <file>');
  else if (command === 'start' && /^\d+$/.test(arg ?? '')) r = start(root, arg);
  else if (command === 'red') r = red(root);
  else if (command === 'green') r = green(root);
  else if (command === 'review') r = review(root);
  else if (command === 'status') r = status(root);
  else if (['abort', 'resume', 'accept'].includes(command) || (command === 'maintenance' && ['on', 'off'].includes(arg))) r = human(root, command, arg);
  else r = out(3, 'usage: gate.mjs start <ticket> | red | green | review | status | resume | abort | accept | maintenance on|off');
  (r.code === 0 ? process.stdout : process.stderr).write(r.message + '\n');
  return r.code;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    process.exit(main(process.argv.slice(2)));
  } catch (e) {
    process.stderr.write(`gate could not run: ${e.message}\n`);
    process.exit(3);
  }
}
