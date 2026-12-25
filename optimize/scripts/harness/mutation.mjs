#!/usr/bin/env node
/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
// Mutation testing on the diff. For the production classes a change touches under the scope
// paths, it runs PIT on those classes with the unit tests that name them, then keeps only the
// mutants on the changed lines. A mutant no test notices on a changed line fails the check.
//
//   node optimize/scripts/harness/mutation.mjs                    origin/main...HEAD
//   node optimize/scripts/harness/mutation.mjs --base origin/main --json
//
// Exit 0: nothing to mutate, or every mutant on the changed lines was killed. Exit 1: open
// mutants (listed with the id to put in mutation-accepted.json when a person judges one
// equivalent). Exit 3: PIT could not run. PIT runs unit tests only, never *IT classes.

import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { changedLines, fill, git, inputsFingerprint, inScope, isProduction, isTest, javaClassName, javaEnv, loadConfig, mutantId, openMutants, owningModule, parseMutations, readIfExists, repoRoot, run, stateDir } from './lib.mjs';

/**
 * Production and test files in scope that differ from HEAD or are not committed. PIT compiles the
 * working tree, while the classes and lines to judge come from the committed diff, so with such
 * files a mutant can fall outside the judged lines and the check would pass wrongly.
 */
export function uncommittedInputs(files, config) {
  return [...new Set(files)].filter((f) => f && inScope(f, config) && (isProduction(f, config) || isTest(f, config))).sort();
}

/** Changed production classes: [{ file, module, className, lines:Set }]. */
export function targets(root, base, config) {
  const diff = git(['diff', '-U0', '--diff-filter=AMR', `${base}...HEAD`, '--', ...config.scopePaths], root);
  return Object.entries(changedLines(diff))
    .filter(([file]) => inScope(file, config) && isProduction(file, config) && existsSync(join(root, file)))
    .map(([file, lines]) => ({ file, module: owningModule(root, file), className: javaClassName(file), lines }))
    .sort((a, b) => a.file.localeCompare(b.file));
}

/** Unit test classes of a module that name one of the simple class names. */
export function testsFor(root, module, simpleNames, config) {
  const files = git(['ls-files', '--cached', '--others', '--exclude-standard', '--', module], root).split('\n');
  return files
    .filter((f) => f.endsWith('.java') && isTest(f, config) && /\/src\/test\/java\//.test(f))
    .filter((f) => {
      const source = readIfExists(join(root, f)) ?? '';
      return simpleNames.some((n) => new RegExp(`\\b${n}\\b`).test(source));
    })
    .map(javaClassName)
    .sort();
}

function main(argv) {
  const flag = (name) => (argv.includes(name) ? argv[argv.indexOf(name) + 1] : null);
  const config = loadConfig();
  const root = repoRoot();
  const base = flag('--base') ?? config.mutation.base;
  const uncommitted = uncommittedInputs([...git(['diff', '--name-only', 'HEAD'], root).split('\n'), ...git(['ls-files', '--others', '--exclude-standard'], root).split('\n')], config);
  if (uncommitted.length > 0) {
    process.stderr.write(`Mutation check did not run: it judges the committed change, and these files have uncommitted changes. Commit or stash them first:\n${uncommitted.map((f) => `- ${f}`).join('\n')}\n`);
    return 3;
  }
  // What this run measures: the diff from this base, with the content as it is now.
  const baseSha = git(['merge-base', base, 'HEAD'], root).trim();
  const fingerprint = inputsFingerprint(root, baseSha, config);
  const all = targets(root, base, config);
  if (all.length === 0) {
    process.stdout.write('Mutation check: no production class in scope changed.\n');
    return 0;
  }
  const accepted = JSON.parse(readIfExists(join(root, config.mutation.acceptedFile)) ?? '[]');
  const open = [];
  const untested = [];
  let total = 0;
  for (const module of [...new Set(all.map((t) => t.module))].sort()) {
    const mine = all.filter((t) => t.module === module);
    const tests = testsFor(root, module, mine.map((t) => t.className.split('.').pop()), config);
    if (tests.length === 0) {
      untested.push(...mine.map((t) => t.className));
      continue;
    }
    const argv2 = fill(config.mutation.command, { module, classes: mine.flatMap((t) => [t.className, `${t.className}$*`]).join(','), tests: tests.join(',') });
    process.stderr.write(`Mutation check: PIT on ${mine.length} class(es) in ${module} with ${tests.length} test class(es)...\n`);
    const r = run(argv2, { cwd: root, env: javaEnv(config), timeoutSeconds: config.mutation.timeoutSeconds });
    const reportPath = join(root, module, 'target', 'pit-reports', 'mutations.xml');
    if (r.status !== 0 || !existsSync(reportPath)) {
      process.stderr.write(`Mutation check could not run PIT in ${module}:\n${r.output.split('\n').filter((l) => /ERROR|BUILD/.test(l)).slice(-25).join('\n')}\n`);
      return 3;
    }
    const mutations = parseMutations(readFileSync(reportPath, 'utf8'));
    total += mutations.filter((m) => mine.some((t) => (m.mutatedClass === t.className || m.mutatedClass.startsWith(`${t.className}$`)) && t.lines.has(m.lineNumber))).length;
    open.push(...openMutants(mutations, mine, accepted));
  }
  const result = { base, classes: all.map((t) => t.className), mutantsOnChangedLines: total, open: open.map((m) => ({ id: mutantId(m), class: m.mutatedClass, line: m.lineNumber, status: m.status, mutator: m.mutator.split('.').pop(), description: m.description })), untested };
  // Kept for the risk score, which reports mutation evidence only for the base and content it was measured on.
  mkdirSync(stateDir(root), { recursive: true });
  writeFileSync(join(stateDir(root), 'mutation-last.json'), JSON.stringify({ head: git(['rev-parse', 'HEAD'], root).trim(), baseSha, fingerprint, ...result }, null, 2) + '\n');
  if (argv.includes('--json')) {
    process.stdout.write(JSON.stringify(result, null, 2) + '\n');
  } else {
    process.stdout.write(`Mutation check: ${all.length} changed class(es), ${total} mutant(s) on changed lines, ${open.length} open.\n`);
    for (const c of untested) process.stdout.write(`- ${c}: no unit test names this class, so nothing checks the change\n`);
    for (const m of result.open) process.stdout.write(`- ${m.class}:${m.line} ${m.status} ${m.mutator}: ${m.description}\n    id: ${m.id}\n`);
  }
  const failed = open.length > 0 || untested.length > 0;
  return failed && config.mutation.blocking ? 1 : 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    process.exit(main(process.argv.slice(2)));
  } catch (e) {
    process.stderr.write(`mutation check could not run: ${e.message}\n`);
    process.exit(3);
  }
}
