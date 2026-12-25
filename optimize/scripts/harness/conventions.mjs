#!/usr/bin/env node
/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
// Code conventions that only show in source code, checked on the lines a change adds. Existing
// code is never reported, so no baseline is needed. Rules live in conventions.config.json.
// Conventions that show in compiled classes (layering, immutability, injection) are in
// OptimizeConventionsArchTest.
//
//   node optimize/scripts/harness/conventions.mjs             lines added in origin/main...HEAD
//   node optimize/scripts/harness/conventions.mjs --staged    lines added in the index
//   node optimize/scripts/harness/conventions.mjs --base <ref> [--json]
//
// A line is exempt when it ends with a comment "// conventions:allow <rule id> <reason>".
// Exit 0: no error-level finding. Exit 1: at least one. Exit 3: could not run.

import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { git, repoRoot } from './lib.mjs';

const HERE = dirname(fileURLToPath(import.meta.url));

export function loadConventions() {
  return JSON.parse(readFileSync(join(HERE, 'conventions.config.json'), 'utf8'));
}

/** Unified diff (-U0) -> [{ file, line, text }] for every added line. */
export function addedLines(diff) {
  const out = [];
  let file = null;
  let line = 0;
  for (const l of diff.split('\n')) {
    let m;
    if ((m = /^\+\+\+ b\/(.+)$/.exec(l))) file = m[1];
    else if (/^\+\+\+ /.test(l)) file = null;
    else if ((m = /^@@ -\d+(?:,\d+)? \+(\d+)(?:,\d+)? @@/.exec(l))) line = Number(m[1]);
    else if (file && l.startsWith('+')) out.push({ file, line: line++, text: l.slice(1) });
  }
  return out;
}

const isComment = (text) => /^\s*(\/\/|\/?\*)/.test(text);

/** Pure: added lines + config -> findings sorted by file, line, rule. */
export function lint(lines, config) {
  const rules = config.rules.map((r) => ({ ...r, filesRe: new RegExp(r.files), patternRe: new RegExp(r.pattern) }));
  const findings = [];
  for (const { file, line, text } of lines) {
    if (isComment(text)) continue;
    for (const r of rules) {
      if (!r.filesRe.test(file) || !r.patternRe.test(text)) continue;
      const allow = new RegExp(`//\\s*${config.allowMarker}\\s+${r.id}\\s+\\S`).test(text);
      if (!allow) findings.push({ file, line, rule: r.id, severity: r.severity, message: r.message, text: text.trim() });
    }
  }
  return findings.sort((a, b) => a.file.localeCompare(b.file) || a.line - b.line || a.rule.localeCompare(b.rule));
}

export function render(findings) {
  const errors = findings.filter((f) => f.severity === 'error').length;
  const head = `Conventions: ${errors} error(s), ${findings.length - errors} warning(s) on the added lines.`;
  return [head, ...findings.map((f) => `- ${f.severity === 'error' ? 'ERROR' : 'warn '} ${f.file}:${f.line} [${f.rule}] ${f.message}\n    ${f.text}`)].join('\n');
}

function main(argv) {
  const config = loadConventions();
  const root = repoRoot();
  const baseAt = argv.indexOf('--base');
  const range = argv.includes('--staged') ? ['--cached'] : [`${baseAt >= 0 ? argv[baseAt + 1] : config.base}...HEAD`];
  const diff = git(['diff', '-U0', '--diff-filter=AMR', ...range, '--', ...config.scopePaths], root);
  const findings = lint(addedLines(diff), config);
  console.log(argv.includes('--json') ? JSON.stringify(findings, null, 2) : render(findings));
  return findings.some((f) => f.severity === 'error') ? 1 : 0;
}

if (process.argv[1] && fileURLToPath(import.meta.url) === process.argv[1]) {
  try {
    process.exit(main(process.argv.slice(2)));
  } catch (e) {
    console.error(`conventions could not run: ${e.message}`);
    process.exit(3);
  }
}
