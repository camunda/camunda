#!/usr/bin/env node
/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
// Ticket definition check: is a ticket ready to be implemented? It reads the GitHub issue and the
// scenario file optimize/features/ticket-<n>.feature and answers READY or NOT READY. No judgement
// is involved: the same issue text and the same scenario file always give the same report, and
// the report carries a hash of that input.
//
//   node optimize/scripts/harness/ticket.mjs check 72057             exit 0 READY, 1 NOT READY
//   node optimize/scripts/harness/ticket.mjs check 72057 --json
//   node optimize/scripts/harness/ticket.mjs check 72057 --body-file issue.md   no GitHub lookup
//   node optimize/scripts/harness/ticket.mjs selfcheck 72057         proves the check is repeatable
//
// READY means: the required sections are filled, there are checkbox acceptance criteria, nothing
// is marked open or undecided, every "Depends on #n" issue is closed, and the scenario file is
// valid Gherkin in which every scenario has one @scenario-<ticket>-<k> tag, names the criteria it
// proves with @ac-<i>, has Given, When and Then in that order, uses no vague words, and every
// criterion is covered by a scenario or by a line "# harness: ac-<i> not-a-scenario <reason>".

import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { featurePathFor, loadConfig, parseTicket, readIfExists, renderReport, repoRoot, run, validateDefinition } from './lib.mjs';

function gh(args, root) {
  const r = run(['gh', ...args], { cwd: root, env: process.env, timeoutSeconds: 60 });
  if (r.status !== 0) throw new Error(`gh ${args.join(' ')} failed: ${r.output.trim()}`);
  return r.stdout;
}

/** Reads the inputs and runs the check. `bodyFile` skips GitHub; dependencies are then unknown. */
export function checkTicket(root, ticket, { bodyFile = null, featureFile = null } = {}) {
  const config = loadConfig();
  const featurePath = featureFile ?? featurePathFor(ticket, config);
  const featureText = readIfExists(join(root, featurePath));
  let body;
  let closedIssues = null;
  if (bodyFile) {
    body = readFileSync(bodyFile, 'utf8');
  } else {
    body = JSON.parse(gh(['issue', 'view', String(ticket), '--repo', config.ticket.repo, '--json', 'body'], root)).body;
    closedIssues = parseTicket(body).dependsOn.filter((d) => JSON.parse(gh(['issue', 'view', String(d), '--repo', config.ticket.repo, '--json', 'state'], root)).state === 'CLOSED');
  }
  return { body, featurePath, featureText, report: validateDefinition({ ticket, body, featureText, featurePath, closedIssues, config }) };
}

function main(argv) {
  const [command, ticket, ...rest] = argv;
  const flag = (name) => (rest.includes(name) ? rest[rest.indexOf(name) + 1] : null);
  if (!['check', 'selfcheck'].includes(command) || !/^\d+$/.test(ticket ?? '')) {
    process.stderr.write('usage: ticket.mjs check|selfcheck <issue number> [--body-file f] [--feature f] [--json]\n');
    return 3;
  }
  const root = repoRoot();
  const opts = { bodyFile: flag('--body-file'), featureFile: flag('--feature') };
  const first = checkTicket(root, ticket, opts);
  if (command === 'selfcheck') {
    const second = checkTicket(root, ticket, opts);
    const same = JSON.stringify(first.report) === JSON.stringify(second.report);
    process.stdout.write(`${same ? 'REPEATABLE' : 'NOT REPEATABLE'}: two independent runs, input ${first.report.inputHash.slice(0, 12)} and ${second.report.inputHash.slice(0, 12)}\n`);
    return same ? 0 : 1;
  }
  process.stdout.write((rest.includes('--json') ? JSON.stringify(first.report, null, 2) : renderReport(first.report)) + '\n');
  return first.report.ok ? 0 : 1;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    process.exit(main(process.argv.slice(2)));
  } catch (e) {
    process.stderr.write(`ticket check could not run: ${e.message}\n`);
    process.exit(3);
  }
}
