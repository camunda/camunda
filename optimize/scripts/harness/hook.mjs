#!/usr/bin/env node
/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
// Claude Code hooks of the Optimize delivery harness. Wired in .claude/settings.json:
//
//   PreToolUse  Edit|Write|MultiEdit|NotebookEdit   node hook.mjs pre-edit
//   PreToolUse  Bash                                node hook.mjs pre-bash
//   Stop                                            node hook.mjs stop
//
// Each reads the hook JSON on stdin. Exit 0 lets the action through, exit 2 blocks it and the
// text on stderr is what the agent reads. Nothing outside the scope paths of harness.config.json
// is ever blocked, so other modules of the monorepo are not affected.

import { existsSync, readFileSync } from 'node:fs';
import { resolve, isAbsolute, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { blessProduction, featurePathFor, guardPath, inScope, isHarnessState, stateDir, productionChanges, isProduction, isProtected, loadConfig, maintenancePath, protectedCommandAllowed, readState, relPath, repoRoot, writeState } from './lib.mjs';
import { green, review } from './gate.mjs';

const allow = () => ({ code: 0, message: '' });
const block = (message) => ({ code: 2, message });

/** Pure decision for an edit of `path` (repo-relative) in the given state. */
export function decideEdit(path, state, config, maintenance = false) {
  if (maintenance || path.startsWith('..')) return allow();
  if (isProtected(path, config)) return block(`${path} is part of the delivery harness. Agents do not change it. Tell the user what you wanted to change and why.`);
  if (!inScope(path, config)) return allow();
  const active = !['none', 'done'].includes(state.phase);
  if (active && path === featurePathFor(state.ticket, config)) return block(`The scenarios of ticket #${state.ticket} are frozen while it is in progress. If a scenario is wrong, stop and tell the user.`);
  if (!isProduction(path, config)) return allow();
  switch (state.phase) {
    case 'green':
      return allow();
    case 'red':
      return block(`Ticket #${state.ticket} is in the red phase: no production code yet. Write a failing test for each scenario (${state.scenarios.join(', ')}), tagged @Tag("<scenario>"), then run: node optimize/scripts/harness/gate.mjs red`);
    case 'review':
      return block(`Ticket #${state.ticket} is in review. Do not change production code; stop, and the review runs.`);
    case 'escalated':
      return block(`Ticket #${state.ticket} was handed back to a person (${state.escalation}). Do not change code. Report to the user and stop.`);
    default:
      return block('No ticket is active, so production code under optimize/ is blocked. Check the ticket and start it first:\n  node optimize/scripts/harness/ticket.mjs check <issue number>\n  node optimize/scripts/harness/gate.mjs start <issue number>\nIf the ticket is NOT READY, tell the user what is missing; do not work around it.');
  }
}

// The harness named by any spelling of its path: with or without the trailing slash, or by the
// name of one of its scripts after a cd into a parent directory.
const HARNESS_NAMES = /scripts[\\/]+harness\b|optimize-harness|\b(gate|hook|ticket|mutation|conventions|risk)\.mjs\b|\bharness\.(config\.json|test\.mjs)\b/;
const CD_TOWARDS_HARNESS = /\b(cd|pushd)\s+\S*(optimize|scripts)\b/;

/**
 * Protected single files, split into directory and name. A name such as settings.json is common
 * outside the harness, so it counts only when the command or its directory also reaches the
 * file's own directory.
 */
const protectedFiles = (config) =>
  config.protectedPaths
    .filter((p) => !p.endsWith('/') && p.includes('/'))
    .map((p) => ({ parent: p.slice(0, p.lastIndexOf('/')), name: p.slice(p.lastIndexOf('/') + 1) }));

/** Does a shell command, run in `cwd` (repo-relative), reach the harness or its state? */
export function touchesHarness(command, config, cwd = '') {
  const dir = cwd.replace(/\/+$/, '');
  if (config.protectedPaths.some((p) => dir === p.replace(/\/+$/, '') || dir.startsWith(p))) return true;
  if (config.protectedPaths.some((p) => command.includes(p.replace(/\/+$/, ''))) || HARNESS_NAMES.test(command)) return true;
  if (protectedFiles(config).some(({ parent, name }) => command.includes(name) && (command.includes(parent) || dir === parent || dir.startsWith(`${parent}/`)))) return true;
  const onTheWay = config.protectedPaths.some((p) => dir !== '' && p.startsWith(`${dir}/`)) || CD_TOWARDS_HARNESS.test(command);
  return onTheWay && /\bharness\b/.test(command);
}

/** Pure decision for a shell command run in `cwd` (repo-relative). */
export function decideBash(command, config, maintenance = false, cwd = '') {
  if (maintenance) return allow();
  if (!touchesHarness(command, config, cwd) || protectedCommandAllowed(command)) return allow();
  return block('This command touches the delivery harness or its state. Agents may only read it and run, from the repository root and by full path: ticket.mjs check|selfcheck, gate.mjs start|red|green|review|status, mutation.mjs, conventions.mjs, risk.mjs, harness.test.mjs. Anything else is for the user to run.');
}

/**
 * Production code may only change in the green phase, whichever tool writes it. The edit hook
 * stops Edit and Write up front; a shell command cannot be judged before it runs, so its effect
 * is checked afterwards, on the content of the files.
 */
function guard(root, config, state) {
  if (state.phase === 'green') {
    blessProduction(root, config);
    return allow();
  }
  const changed = productionChanges(root, config);
  if (changed.length === 0) return allow();
  return block(`Production code changed outside the green phase (phase "${state.phase}"):\n${changed.map((f) => `- ${f}`).join('\n')}\nUndo these changes. Production code is written only after "gate.mjs red" has passed for a started ticket. If the user made them, the user runs: node optimize/scripts/harness/gate.mjs accept`);
}

function stop(root, config) {
  let state = readState(root);
  const g0 = guard(root, config, state);
  if (g0.code !== 0) return g0;
  if (state.phase === 'green') {
    const g = green(root);
    if (g.code === 2) return block(g.message);
    if (g.code !== 0) {
      state = readState(root);
      const blocks = (state.stopBlocks ?? 0) + 1;
      writeState(root, { ...state, stopBlocks: blocks });
      if (blocks > config.review.maxStopBlocks) return { code: 0, message: `Ticket #${state.ticket} is still not green after ${config.review.maxStopBlocks} blocked stops; letting you stop. It stays in phase green.` };
      return block(`You cannot finish yet (${blocks} of ${config.review.maxStopBlocks}). ${g.message}\nIf you are blocked on a question for the user, ask it plainly and stop again.`);
    }
    state = readState(root);
  }
  if (state.phase === 'review') {
    const r = review(root);
    return r.code === 0 ? { code: 0, message: r.message } : block(r.message);
  }
  return allow();
}

function main(event) {
  if (process.env.OPTIMIZE_HARNESS_REVIEWER === '1') return allow(); // the reviewer started by gate.mjs
  const input = JSON.parse(readFileSync(0, 'utf8'));
  const config = loadConfig();
  const root = repoRoot(input.cwd ?? process.cwd());
  const maintenance = existsSync(maintenancePath(root));
  if (event === 'pre-edit') {
    const file = input?.tool_input?.file_path ?? input?.tool_input?.notebook_path;
    if (!file) return allow();
    // Checked on the absolute path: the state lives in the git directory, which for a worktree is outside the checkout.
    if (!maintenance && isHarnessState(resolve(input.cwd ?? root, file), stateDir(root))) return block('This file is state of the delivery harness. Agents do not change it; the gates and the user do.');
    return decideEdit(relPath(root, isAbsolute(file) ? file : join(input.cwd ?? root, file)), readState(root), config, maintenance);
  }
  if (event === 'pre-bash') {
    // Without a baseline the first command's own writes would become the allowed state.
    if (!maintenance && !existsSync(guardPath(root))) blessProduction(root, config);
  }
  if (event === 'pre-bash') return decideBash(input?.tool_input?.command ?? '', config, maintenance, relPath(root, resolve(input.cwd ?? root)));
  if (maintenance && ['post-bash', 'stop'].includes(event)) {
    blessProduction(root, config); // what a person allowed during maintenance is the new baseline
    return allow();
  }
  if (event === 'post-bash') return guard(root, config, readState(root));
  if (event === 'stop') return stop(root, config);
  return allow();
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  let result;
  try {
    result = main(process.argv[2]);
  } catch (e) {
    // Not blocking: a broken harness must not lock anyone out. The pre-push and CI checks remain.
    process.stderr.write(`optimize harness hook failed, not blocking: ${e.message}\n`);
    process.exit(1);
  }
  if (result.message) process.stderr.write(result.message + '\n');
  process.exit(result.code);
}
