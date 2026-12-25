/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
// Run: node --test optimize/scripts/harness/harness.test.mjs
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { describe, it } from 'node:test';
import { fileURLToPath } from 'node:url';
import { blankJava, changedLines, commitsSince, compileErrorFiles, compileErrors, guardViolations, isHarnessState, isReportOf, mutantId, worstStatus, openMutants, parseFeature, parseMutations, parseTestReport, parseTicket, parseVerdict, protectedCommandAllowed, scenarioTestsInSource, untouchedSince, validateDefinition } from './lib.mjs';
import { decideBash, decideEdit } from './hook.mjs';
import { uncommittedInputs } from './mutation.mjs';

const config = JSON.parse(readFileSync(join(dirname(fileURLToPath(import.meta.url)), 'harness.config.json'), 'utf8'));

const BODY = `### Description
Grant and revoke access.

### Motivation
Admins need it.

### Acceptance criteria
- [ ] No grant gives 403
- [ ] A grant gives access
- [ ] Passes on Elasticsearch and OpenSearch

### Links
- Parent: #1
`;

const FEATURE = `@ticket-7
Feature: Access is decided from the store
  # harness: ac-3 not-a-scenario CI runs every scenario on both databases

  Background:
    Given Optimize runs with the access store

  @scenario-7-1 @ac-1
  Scenario: A user without a grant is refused
    Given the user "ada" has no ACCESS grant
    When "ada" opens Optimize
    Then she gets status 403

  @scenario-7-2 @ac-2
  Scenario Outline: A grant gives access
    Given the <kind> "x" has an ACCESS grant
    When "x" calls the API
    Then the call is accepted

    Examples:
      | kind   |
      | user   |
      | client |
`;

const check = (over = {}) => validateDefinition({ ticket: 7, body: BODY, featureText: FEATURE, featurePath: 'optimize/features/ticket-7.feature', closedIssues: [], config, ...over });
const rules = (r) => r.problems.map((p) => p.rule);

describe('ticket definition', () => {
  it('should accept a complete ticket with scenarios for every criterion', () => {
    const r = check();
    assert.deepEqual(r.problems, []);
    assert.equal(r.ok, true);
    assert.deepEqual(r.scenarios, ['scenario-7-1', 'scenario-7-2']);
  });

  it('should give the same report and hash for the same input', () => {
    assert.equal(JSON.stringify(check()), JSON.stringify(check()));
    assert.equal(check().inputHash, check({ body: BODY.replace(/\n/g, '\r\n') }).inputHash);
    assert.notEqual(check().inputHash, check({ body: BODY + 'x' }).inputHash);
  });

  it('should reject a missing scenario file', () => {
    assert.deepEqual(rules(check({ featureText: null })), ['feature-missing']);
  });

  it('should reject a ticket with an open point or a missing section', () => {
    assert.ok(rules(check({ body: BODY.replace('Admins need it.', 'Open: shared components or an embedded app.') })).includes('ticket-unresolved'));
    assert.ok(rules(check({ body: BODY.replace('Admins need it.', 'The runner is not decided yet.') })).includes('ticket-unresolved'));
    assert.ok(rules(check({ body: BODY.replace('### Motivation\nAdmins need it.\n', '') })).includes('ticket-section'));
  });

  it('should reject open and unchecked dependencies', () => {
    const body = BODY + 'Depends on #70 (M1) and #71.\n';
    assert.deepEqual(parseTicket(body).dependsOn, [70, 71]);
    assert.deepEqual(rules(check({ body, closedIssues: [70] })), ['ticket-dependency-open']);
    assert.deepEqual(rules(check({ body, closedIssues: null })), ['ticket-dependency-unknown']);
    assert.equal(check({ body, closedIssues: [70, 71] }).ok, true);
  });

  it('should reject a criterion that no scenario covers', () => {
    assert.deepEqual(rules(check({ featureText: FEATURE.replace(/  # harness.*\n/, '') })), ['criterion-uncovered']);
    assert.ok(rules(check({ featureText: FEATURE.replace('@ac-2', '@ac-9') })).includes('feature-ac-range'));
  });

  it('should reject scenarios without ids, with duplicate ids or for another ticket', () => {
    assert.ok(rules(check({ featureText: FEATURE.replace('@scenario-7-2', '') })).includes('scenario-id'));
    assert.ok(rules(check({ featureText: FEATURE.replace('@scenario-7-2', '@scenario-7-1') })).includes('scenario-id-duplicate'));
    assert.ok(rules(check({ featureText: FEATURE.replace('@ticket-7', '@ticket-8') })).includes('feature-ticket-tag'));
  });

  it('should reject a scenario without When or Then, or out of order', () => {
    assert.ok(rules(check({ featureText: FEATURE.replace('    When "ada" opens Optimize\n', '') })).includes('scenario-when'));
    assert.ok(rules(check({ featureText: FEATURE.replace('    Then she gets status 403\n', '') })).includes('scenario-then'));
    assert.ok(rules(check({ featureText: FEATURE.replace('    Then she gets status 403\n', '    Then she gets status 403\n    When she retries\n') })).includes('scenario-order'));
  });

  it('should reject vague or two-outcome steps', () => {
    assert.ok(rules(check({ featureText: FEATURE.replace('she gets status 403', 'it should work as expected') })).includes('step-vague'));
    assert.ok(rules(check({ featureText: FEATURE.replace('she gets status 403', 'she gets 403 or 404') })).includes('step-ambiguous'));
  });

  it('should reject an outline placeholder without an Examples column', () => {
    assert.ok(rules(check({ featureText: FEATURE.replace('| kind   |', '| type   |') })).includes('outline-placeholder'));
  });

  it('should report lines it cannot read', () => {
    assert.equal(parseFeature('Feature: x\n\n  Scenario: a\n    Givn nothing\n').errors[0].rule, 'syntax');
  });
});

describe('scenario tests in Java sources', () => {
  const SRC = `package x;
// @Tag("scenario-7-9") in a comment does not count
class FooTest {
  @Test
  @Tag("scenario-7-1")
  void shouldRefuse() {}

  @ParameterizedTest
  @ValueSource(strings = {"a", "b"})
  @Tag("scenario-7-2") @Tag("scenario-7-1")
  void shouldAccept(final String kind) {}

  @Test
  void shouldDoSomethingElse() {}

  @Disabled("later") @Test @Tag("scenario-7-2")
  void shouldBeDisabled() {}

  @Tag("scenario-7-1")
  void helper() {}
}`;
  it('should map tagged test methods to scenarios', () => {
    assert.deepEqual(scenarioTestsInSource(SRC).map(({ span, ...rest }) => rest), [
      { method: 'shouldRefuse', tags: ['scenario-7-1'], disabled: false, renamed: false, nested: '' },
      { method: 'shouldAccept', tags: ['scenario-7-2', 'scenario-7-1'], disabled: false, renamed: false, nested: '' },
      { method: 'shouldBeDisabled', tags: ['scenario-7-2'], disabled: true, renamed: false, nested: '' },
    ]);
  });
  it('should apply a class-level tag to every test', () => {
    const r = scenarioTestsInSource('@Tag("scenario-7-3")\nclass T {\n @Test\n void a() {}\n @Test void b() {}\n}');
    assert.deepEqual(r.map((t) => [t.method, t.tags]), [['a', ['scenario-7-3']], ['b', ['scenario-7-3']]]);
  });
});

describe('reports', () => {
  it('should read surefire results', () => {
    const xml = '<testsuite><testcase name="a" classname="X" time="0"/><testcase name="b(String)[1]" classname="X"><failure message="m">t</failure></testcase><testcase name="c" classname="X"><skipped/></testcase><testcase name="d" classname="X"><error/></testcase></testsuite>';
    assert.deepEqual(parseTestReport(xml), [{ method: 'a', className: 'X', status: 'passed' }, { method: 'b', className: 'X', status: 'failed' }, { method: 'c', className: 'X', status: 'skipped' }, { method: 'd', className: 'X', status: 'failed' }]);
  });

  it('should list the files javac failed on', () => {
    const out = '[INFO] x\n[ERROR] COMPILATION ERROR : \n[ERROR] /r/optimize/backend/src/test/java/a/FooTest.java:[14,20] cannot find symbol\n[ERROR] /r/optimize/backend/src/test/java/a/FooTest.java:[20,34] cannot find symbol\n[ERROR] /r/optimize/backend/src/test/java/a/Bar.java:[1,1] x\n';
    assert.deepEqual(compileErrorFiles(out, '/r'), ['optimize/backend/src/test/java/a/Bar.java', 'optimize/backend/src/test/java/a/FooTest.java']);
  });

  it('should read the changed lines of a diff', () => {
    const diff = 'diff --git a/A.java b/A.java\n--- a/A.java\n+++ b/A.java\n@@ -3,0 +4,2 @@\n+x\n+y\n@@ -10 +12 @@\n-a\n+b\n@@ -20,2 +21,0 @@\n-gone\ndiff --git a/B.java b/B.java\n--- a/B.java\n+++ /dev/null\n@@ -1 +0,0 @@\n-x\n';
    assert.deepEqual([...changedLines(diff)['A.java']], [4, 5, 12]);
    assert.equal(changedLines(diff)['B.java'], undefined);
  });

  const MUT = `<mutations>
<mutation detected='false' status='SURVIVED' numberOfTestsRun='1'><sourceFile>Foo.java</sourceFile><mutatedClass>x.Foo</mutatedClass><mutatedMethod>a</mutatedMethod><methodDescription>()Z</methodDescription><lineNumber>12</lineNumber><mutator>org.pitest.M1</mutator><description>replaced &lt; with &gt;=</description></mutation>
<mutation detected='true' status='KILLED'><sourceFile>Foo.java</sourceFile><mutatedClass>x.Foo</mutatedClass><mutatedMethod>a</mutatedMethod><methodDescription>()Z</methodDescription><lineNumber>12</lineNumber><mutator>org.pitest.M2</mutator><description>d</description></mutation>
<mutation detected='false' status='NO_COVERAGE'><sourceFile>Foo.java</sourceFile><mutatedClass>x.Foo$Inner</mutatedClass><mutatedMethod>b</mutatedMethod><methodDescription>()V</methodDescription><lineNumber>4</lineNumber><mutator>org.pitest.M3</mutator><description>e</description></mutation>
<mutation detected='false' status='SURVIVED'><sourceFile>Foo.java</sourceFile><mutatedClass>x.Foo</mutatedClass><mutatedMethod>c</mutatedMethod><methodDescription>()V</methodDescription><lineNumber>99</lineNumber><mutator>org.pitest.M4</mutator><description>f</description></mutation>
<mutation detected='false' status='SURVIVED'><sourceFile>Foo.java</sourceFile><mutatedClass>x.Foobar</mutatedClass><mutatedMethod>c</mutatedMethod><methodDescription>()V</methodDescription><lineNumber>12</lineNumber><mutator>org.pitest.M5</mutator><description>g</description></mutation>
</mutations>`;
  it('should keep only unnoticed mutants on changed lines of the changed class', () => {
    const all = parseMutations(MUT);
    assert.equal(all.length, 5);
    assert.equal(all[0].description, 'replaced < with >=');
    const targets = [{ className: 'x.Foo', lines: new Set([4, 12]) }];
    assert.deepEqual(openMutants(all, targets).map((m) => m.mutator), ['org.pitest.M3', 'org.pitest.M1']);
    assert.deepEqual(openMutants(all, targets, [{ id: mutantId(all[0]), reason: 'equivalent' }]).map((m) => m.mutator), ['org.pitest.M3']);
  });

  it('should read a reviewer verdict and refuse anything else', () => {
    assert.deepEqual(parseVerdict('{"findings":[]}'), { pass: true, findings: [], mustFix: [] });
    assert.equal(parseVerdict('{"findings":[{"severity":"note","summary":"s"}]}').pass, true);
    assert.equal(parseVerdict('text {"findings":[{"severity":"must-fix","summary":"s","file":"a","line":3}]} text').pass, false);
    assert.equal(parseVerdict('looks good to me'), null);
    assert.equal(parseVerdict('{"findings":[{"severity":"blocker","summary":"s"}]}'), null);
    assert.equal(parseVerdict('{"verdict":"pass"}'), null);
  });
});

describe('hook decisions', () => {
  const prod = 'optimize/backend/src/main/java/io/camunda/optimize/Foo.java';
  const test = 'optimize/backend/src/test/java/io/camunda/optimize/FooTest.java';
  const st = (phase) => ({ phase, ticket: 7, scenarios: ['scenario-7-1'], escalation: 'x' });

  it('should block production code in every phase but green', () => {
    for (const phase of ['none', 'red', 'review', 'escalated', 'done']) assert.equal(decideEdit(prod, st(phase), config).code, 2, phase);
    assert.equal(decideEdit(prod, st('green'), config).code, 0);
  });

  it('should always allow tests and anything outside the scope', () => {
    for (const phase of ['none', 'red', 'green', 'review', 'escalated', 'done']) {
      assert.equal(decideEdit(test, st(phase), config).code, 0, phase);
      assert.equal(decideEdit('zeebe/engine/src/main/java/io/camunda/zeebe/Foo.java', st(phase), config).code, 0, phase);
      assert.equal(decideEdit('optimize/client/src/modules/x.js', st(phase), config).code, 0, phase);
    }
  });

  it('should freeze the scenarios of the active ticket and protect the harness', () => {
    assert.equal(decideEdit('optimize/features/ticket-7.feature', st('red'), config).code, 2);
    assert.equal(decideEdit('optimize/features/ticket-8.feature', st('red'), config).code, 0);
    assert.equal(decideEdit('optimize/features/ticket-7.feature', st('none'), config).code, 0);
    assert.equal(decideEdit('optimize/scripts/harness/gate.mjs', st('green'), config).code, 2);
    assert.equal(decideEdit('.claude/settings.json', st('none'), config).code, 2);
    assert.equal(decideEdit('optimize/scripts/harness/gate.mjs', st('green'), config, true).code, 0);
  });

  it('should let agents run the gates but not the commands meant for people', () => {
    for (const ok of ['node optimize/scripts/harness/gate.mjs red', 'node optimize/scripts/harness/gate.mjs start 72057', 'node optimize/scripts/harness/ticket.mjs check 72057 --json', 'node --test optimize/scripts/harness/harness.test.mjs', 'node optimize/scripts/harness/risk.mjs --json', 'node optimize/scripts/harness/conventions.mjs --staged', 'cat optimize/scripts/harness/gate.mjs | head -20', 'git status', './mvnw test -pl optimize/backend']) {
      assert.equal(decideBash(ok, config).code, 0, ok);
    }
    for (const no of ['node optimize/scripts/harness/gate.mjs abort', 'node optimize/scripts/harness/gate.mjs resume', 'node optimize/scripts/harness/gate.mjs maintenance on', 'echo x > optimize/scripts/harness/gate.mjs', 'rm -rf .git/optimize-harness', 'cat .git/optimize-harness/state.json; rm .git/optimize-harness/state.json', 'sed -i "" s/a/b/ optimize/scripts/harness/lib.mjs', 'node optimize/scripts/harness/gate.mjs red && node optimize/scripts/harness/gate.mjs abort', 'python3 -c "open(\'.claude/settings.json\',\'w\')"']) {
      assert.equal(decideBash(no, config).code, 2, no);
    }
    assert.equal(protectedCommandAllowed('node optimize/scripts/harness/gate.mjs status'), true);
  });

  it('should leave a settings.json alone that is not the hook registration', () => {
    for (const ok of ['cp /tmp/settings-template.json webapp/settings.json', 'git commit -m "docs: explain settings.json"', 'cat optimize/client/settings.json']) {
      assert.equal(decideBash(ok, config).code, 0, ok);
    }
    assert.equal(decideBash('rm settings.json', config, false, 'webapp').code, 0);
    // The registration itself stays protected, by path or from inside its directory.
    assert.equal(decideBash('rm settings.json', config, false, '.claude').code, 2);
    assert.equal(decideBash('echo {} > .claude/settings.json', config).code, 2);
  });

  it('should refuse to start a ticket from a local copy of the issue', () => {
    const r = spawnSync(process.execPath, [join(dirname(fileURLToPath(import.meta.url)), 'gate.mjs'), 'start', '1', '--body-file', 'issue.md'], { encoding: 'utf8' });
    assert.equal(r.status, 3);
    assert.match(r.stderr, /reads the issue from GitHub/);
  });

  it('should name the uncommitted production and test files that make a mutation run unsound', () => {
    const files = ['optimize/backend/src/main/java/io/camunda/optimize/A.java', 'optimize/backend/src/test/java/io/camunda/optimize/ATest.java', 'optimize/AGENTS.md', 'optimize/client/src/App.tsx', 'zeebe/engine/src/main/java/B.java', ''];
    assert.deepEqual(uncommittedInputs(files, config), ['optimize/backend/src/main/java/io/camunda/optimize/A.java', 'optimize/backend/src/test/java/io/camunda/optimize/ATest.java']);
    assert.deepEqual(uncommittedInputs(['optimize/AGENTS.md'], config), []);
  });

  it('should not take a comment marker inside a Java string for a comment', () => {
    const src = 'class T {\n @Test @Tag("scenario-7-1") void a() { String u = "https://x"; }\n @Test @Tag("scenario-7-2") void b() { missing(); }\n @ParameterizedTest @ValueSource(strings = {"a//b", "/* c"}) @Tag("scenario-7-3")\n void c(String s) { /* } */ }\n}';
    assert.deepEqual(scenarioTestsInSource(src).map((t) => [t.method, t.tags, t.span]), [['a', ['scenario-7-1'], [2, 2]], ['b', ['scenario-7-2'], [3, 3]], ['c', ['scenario-7-3'], [4, 5]]]);
  });

  it('should blank Java comments and literals without moving anything', () => {
    const src = 'a = "x//y"; // "q"\nb = \'"\'; /* {\n } */ c = """\n {" """;';
    const { code, bare } = blankJava(src);
    assert.equal(code, 'a = "x//y";       \nb = \'"\';     \n      c = """\n {" """;');
    assert.equal(bare, 'a =       ;       \nb =    ;     \n      c =    \n       ;');
    assert.equal(bare.length, src.length);
  });

  it('should inspect an amended commit although it does not descend from the blessed one', () => {
    const reflog = [{ sha: 'c2', subject: 'commit (amend): x' }, { sha: 'c1', subject: 'commit: x' }, { sha: 'b0', subject: 'checkout: moving from main to work' }, { sha: 'a0', subject: 'pull: Fast-forward' }];
    assert.deepEqual(commitsSince(reflog, 'c1'), [['c1', 'c2']]);
    assert.deepEqual(commitsSince(reflog, 'b0'), [['c1', 'c2'], ['b0', 'c1']]);
    // A checkout or pull moved HEAD, but nothing was committed here.
    assert.deepEqual(commitsSince(reflog.slice(2), 'a0'), []);
    // The blessed commit is no longer in the reflog: every commit in it is inspected.
    assert.deepEqual(commitsSince(reflog, 'gone'), [['c1', 'c2'], ['b0', 'c1']]);
  });

  it('should keep out of the review what lay unchanged since the ticket started', () => {
    assert.deepEqual(untouchedSince({ 'optimize/AGENTS.md': 'h1', 'optimize/A.java': 'h2', 'optimize/gone.md': 'h3' }, { 'optimize/AGENTS.md': 'h1', 'optimize/A.java': 'h9' }), ['optimize/AGENTS.md']);
    assert.deepEqual(untouchedSince(undefined, { 'optimize/AGENTS.md': 'h1' }), []);
  });

  it('should recognise the harness however a command spells its path', () => {
    for (const no of ['cd optimize/scripts/harness && node gate.mjs maintenance on', 'cd optimize/scripts && node harness/gate.mjs maintenance on', 'cd optimize/scripts && rm -r harness', 'node optimize/scripts//harness/gate.mjs abort', 'git -C optimize/scripts/harness checkout .', 'node gate.mjs maintenance on', 'cd .claude && rm settings.json', 'cd .claude && echo {} > settings.json']) {
      assert.equal(decideBash(no, config).code, 2, no);
    }
    // The working directory counts too: inside the harness every command reaches it.
    assert.equal(decideBash('node -e "require(\'fs\').rmSync(\'lib.mjs\')"', config, false, 'optimize/scripts/harness').code, 2);
    assert.equal(decideBash('rm -r harness', config, false, 'optimize/scripts').code, 2);
    assert.equal(decideBash('cat lib.mjs | head -5', config, false, 'optimize/scripts/harness').code, 0);
    for (const ok of ['git commit -m "docs: describe the test harness of the importer"', 'cd optimize/backend && ls', './mvnw test -pl optimize/backend']) {
      assert.equal(decideBash(ok, config).code, 0, ok);
    }
    assert.equal(decideBash('./mvnw test -pl backend', config, false, 'optimize').code, 0);
  });
});

describe('conventions on added lines', async () => {
  const { addedLines, lint, loadConventions } = await import('./conventions.mjs');
  const conv = loadConventions();
  const main = 'optimize/backend/src/main/java/io/camunda/optimize/Foo.java';
  const test = 'optimize/backend/src/test/java/io/camunda/optimize/FooTest.java';
  const ids = (file, text) => lint([{ file, line: 1, text }], conv).map((f) => f.rule);

  it('should read added lines with their line numbers', () => {
    const diff = 'diff --git a/A.java b/A.java\n--- a/A.java\n+++ b/A.java\n@@ -3,0 +4,2 @@\n+x\n+y\n@@ -10 +12 @@\n-a\n+b\n';
    assert.deepEqual(addedLines(diff), [{ file: 'A.java', line: 4, text: 'x' }, { file: 'A.java', line: 5, text: 'y' }, { file: 'A.java', line: 12, text: 'b' }]);
  });

  it('should flag hand-written string checks', () => {
    assert.deepEqual(ids(main, '    if (name == null || name.isEmpty()) {'), ['string-null-or-empty']);
    assert.deepEqual(ids(main, '    if (dto.getName() == null || dto.getName().isBlank()) {'), ['string-null-or-empty']);
    assert.deepEqual(ids(main, '    if (name.isEmpty() || name == null) {'), ['string-null-or-empty']);
    assert.deepEqual(ids(main, '    return value != null && !value.isBlank();'), ['string-not-null-and-not-empty']);
    assert.deepEqual(ids(main, '    if (name.equals("")) {'), ['equals-empty-string']);
    assert.deepEqual(ids(main, '    if ("".equals(name)) {'), ['equals-empty-string']);
  });

  it('should accept the preferred forms and unrelated checks', () => {
    assert.deepEqual(ids(main, '    if (StringUtils.isBlank(name)) {'), []);
    assert.deepEqual(ids(main, '    if (name == null || other.isEmpty()) {'), []);
    assert.deepEqual(ids(main, '    // if (name == null || name.isEmpty()) {'), []);
    assert.deepEqual(ids('zeebe/engine/src/main/java/Foo.java', 'if (name == null || name.isEmpty()) {'), []);
    assert.deepEqual(ids('optimize/client/src/Foo.java', 'if (name == null || name.isEmpty()) {'), []);
  });

  it('should honour an allow comment that gives a reason', () => {
    assert.deepEqual(ids(main, 'if (a == null || a.isEmpty()) { // conventions:allow string-null-or-empty hot path'), []);
    assert.deepEqual(ids(main, 'if (a == null || a.isEmpty()) { // conventions:allow string-null-or-empty'), ['string-null-or-empty']);
  });

  it('should apply test rules to tests only', () => {
    assert.deepEqual(ids(test, '    Thread.sleep(100);'), ['thread-sleep']);
    assert.deepEqual(ids(main, '    Thread.sleep(100);'), []);
    assert.deepEqual(ids(test, 'import org.junit.Test;'), ['junit4']);
    assert.deepEqual(ids(test, 'import org.junit.jupiter.api.Test;'), []);
    assert.deepEqual(ids(test, '  void testSomething() {'), ['test-name']);
  });

  it('should warn, not fail, on judgement-prone patterns', () => {
    const f = lint([{ file: main, line: 3, text: '    } catch (final Exception e) {' }, { file: main, line: 4, text: '  public void run(final Optional<String> name) {' }, { file: main, line: 5, text: '    log.info("Importing " + name);' }], conv);
    assert.deepEqual(f.map((x) => [x.rule, x.severity]), [['generic-catch', 'warn'], ['optional-parameter', 'warn'], ['log-concatenation', 'warn']]);
  });
});

describe('risk band', async () => {
  const { loadRiskConfig, render, score } = await import('./risk.mjs');
  const rc = loadRiskConfig();
  const facts = (over = {}) => ({ files: ['optimize/backend/src/main/java/a/Foo.java', 'optimize/backend/src/test/java/a/FooTest.java'], productionFiles: ['optimize/backend/src/main/java/a/Foo.java'], productionLines: 40, testFiles: ['optimize/backend/src/test/java/a/FooTest.java'], modules: ['optimize/backend'], outsideScope: [], testsDeleted: [], testsWeakened: [], newDependencies: [], mutationApplies: true, scenarios: { ticket: 7, total: 2, passing: 2 }, review: { fixRounds: 0, open: 0, escalated: false }, mutation: { total: 3, open: 0, untested: 0 }, ...over });

  it('should be low for a small, tested change with all evidence in', () => {
    const r = score(facts(), rc);
    assert.equal(r.score, 0);
    assert.equal(r.band, 'low');
  });

  it('should count missing evidence without calling it a failure', () => {
    const r = score(facts({ scenarios: null, review: null, mutation: null }), rc);
    assert.equal(r.score, rc.points.mutationNotMeasured);
    assert.equal(r.band, 'low');
    assert.match(render(r, rc), /not measured/);
  });

  it('should raise the band for sensitive areas and weak evidence', () => {
    const files = ['optimize/backend/src/main/java/io/camunda/optimize/service/security/Foo.java'];
    const medium = score(facts({ files, productionFiles: files, testFiles: [] }), rc);
    assert.equal(medium.score, rc.points.sensitiveArea + rc.points.productionWithoutTests);
    assert.equal(medium.band, 'medium');
    const high = score(facts({ files, productionFiles: files, testFiles: [], mutation: { total: 4, open: 1, untested: 0 }, newDependencies: ['optimize/backend/pom.xml (+1)'] }), rc);
    assert.equal(high.band, 'high');
    assert.deepEqual(high.factors.filter((f) => f.points > 0).map((f) => f.factor), ['access checks', 'Tests with the change', 'Mutants on changed lines', 'New dependencies']);
  });

  it('should always be high when agent rules or the harness change', () => {
    const r = score(facts({ files: ['optimize/AGENTS.md'], productionFiles: [], testFiles: [], mutationApplies: false, mutation: null }), rc);
    assert.equal(r.band, 'high');
    assert.equal(r.alwaysHigh, true);
  });

  it('should give the same result for the same facts', () => {
    assert.equal(JSON.stringify(score(facts(), rc)), JSON.stringify(score(facts(), rc)));
  });
});

describe('review findings on the gates', () => {
  it('refuses a command with a second line', () => {
    assert.equal(protectedCommandAllowed('node optimize/scripts/harness/gate.mjs status'), true);
    assert.equal(protectedCommandAllowed('node optimize/scripts/harness/gate.mjs status\nrm -rf optimize/scripts/harness'), false);
    assert.equal(protectedCommandAllowed('cat optimize/scripts/harness/lib.mjs\r\ntouch x'), false);
  });

  it('does not let agents accept production changes', () => {
    assert.equal(protectedCommandAllowed('node optimize/scripts/harness/gate.mjs accept'), false);
  });

  it('keeps the worst result of repeated invocations', () => {
    assert.equal(worstStatus(undefined, 'passed'), 'passed');
    assert.equal(worstStatus('failed', 'passed'), 'failed');
    assert.equal(worstStatus('passed', 'failed'), 'failed');
    assert.equal(worstStatus('skipped', 'passed'), 'skipped');
  });

  it('reads the reports of nested classes and of no other class', () => {
    assert.equal(isReportOf('TEST-a.FooTest.xml', 'a.FooTest'), true);
    assert.equal(isReportOf('TEST-a.FooTest$Inner.xml', 'a.FooTest'), true);
    assert.equal(isReportOf('TEST-a.FooTestExtra.xml', 'a.FooTest'), false);
    assert.equal(isReportOf('a.FooTest$Inner.txt', 'a.FooTest'), false);
  });

  it('tells two mutations of one kind in one method apart', () => {
    const m = { mutatedClass: 'C', mutatedMethod: 'm', methodDescription: '()V', mutator: 'X', description: 'negated conditional' };
    assert.notEqual(mutantId({ ...m, index: '5' }), mutantId({ ...m, index: '9' }));
  });

  it('reports production files whose content was not allowed', () => {
    assert.deepEqual(guardViolations({ 'A.java': 'h1' }, { 'A.java': 'h1' }), []);
    assert.deepEqual(guardViolations({ 'A.java': 'h1' }, { 'A.java': 'h2', 'B.java': 'h3' }), ['A.java', 'B.java']);
    assert.deepEqual(guardViolations({ 'A.java': 'h1' }, {}), []);
  });

  it('flags scenario tests the report would list under another name', () => {
    const r = scenarioTestsInSource('class T {\n @Test @DisplayName("x") @Tag("scenario-7-1")\n void a() {}\n @ParameterizedTest(name = "{0}") @Tag("scenario-7-1")\n void b(String s) {}\n @ParameterizedTest @Tag("scenario-7-1")\n void c(String s) {}\n}');
    assert.deepEqual(r.map((t) => [t.method, t.renamed]), [['a', true], ['b', true], ['c', false]]);
  });

  it('keeps same-named tests of sibling nested classes apart', () => {
    const src = 'class T {\n @Nested class A {\n  @Test @Tag("scenario-7-1")\n  void shouldWork() { String s = "}"; }\n }\n @Nested @Tag("scenario-7-2") class B {\n  @Test\n  void shouldWork() {}\n }\n @Test @Tag("scenario-7-3")\n void top() {}\n}';
    assert.deepEqual(scenarioTestsInSource(src).map((t) => [t.nested, t.method, t.tags]), [['A', 'shouldWork', ['scenario-7-1']], ['B', 'shouldWork', ['scenario-7-2']], ['', 'top', ['scenario-7-3']]]);
  });

  it('refuses read-only commands used to write or to run a program', () => {
    const h = 'optimize/scripts/harness/hook.mjs';
    assert.equal(protectedCommandAllowed(`sed -n '1,20p' ${h}`), true);
    assert.equal(protectedCommandAllowed(`sed -n -i '1p' ${h}`), false);
    assert.equal(protectedCommandAllowed(`sed -n '1w /tmp/x' ${h}`), false);
    assert.equal(protectedCommandAllowed(`git diff --output=${h} HEAD`), false);
    assert.equal(protectedCommandAllowed(`git log --output ${h}`), false);
    assert.equal(protectedCommandAllowed(`rg --pre ./x.sh foo ${h}`), false);
    assert.equal(protectedCommandAllowed(`git diff HEAD -- ${h}`), true);
    assert.equal(protectedCommandAllowed(`grep -n output ${h}`), true);
  });

  it('recognises harness state in this checkout and in a worktree', () => {
    assert.equal(isHarnessState('/r/.git/optimize-harness/maintenance', '/r/.git/optimize-harness'), true);
    assert.equal(isHarnessState('/r/.git/worktrees/w/optimize-harness/state.json', '/r/.git/optimize-harness'), true);
    assert.equal(isHarnessState('/r/optimize/backend/src/main/java/A.java', '/r/.git/optimize-harness'), false);
  });

  it('gives each test its own lines, so a compile error counts only for the test it is in', () => {
    const src = 'class T {\n @Test @Tag("scenario-7-1")\n void a() {\n  missing();\n }\n\n @Test\n @Tag("scenario-7-2")\n void b() {\n  ok();\n }\n}';
    assert.deepEqual(scenarioTestsInSource(src).map((t) => [t.method, t.span]), [['a', [2, 5]], ['b', [7, 11]]]);
    assert.deepEqual(compileErrors('[ERROR] /r/a/T.java:[4,3] cannot find symbol\n', '/r'), [{ file: 'a/T.java', line: 4 }]);
  });

  it('refuses read-only commands that would overwrite the hook settings', () => {
    assert.equal(protectedCommandAllowed("sed -n 'w .claude/settings.json' input.txt"), false);
    assert.equal(protectedCommandAllowed('git diff --output=.claude/settings.json'), false);
  });
});
