---
name: gradle-run-build
description: Use when compiling, testing, or packaging the monorepo with gradle. Not for editing the Gradle build (use gradle-build-parity).
---

# Running the Gradle build

Gradle and Maven are expected to behave the same; Maven is used for releasing. Full reference:
[`gradle/README.md`](../../../gradle/README.md) — read it when this skill is not enough, and
update both together. Run everything from the repo root.

## Rules

- Project paths come from `settings.gradle.kts` (`registerProject`), not directories:
  `zeebe/engine` is `:zeebe-workflow-engine`. Look the name up before guessing.
- Scope to one project (`:project:task`). Never run root-level `test`. An unqualified task name
  runs in every project that has it: `./gradlew distTar` also builds Optimize
  (`:camunda-optimize:distTar`). Use `:camunda-zeebe:distTar` or `buildDistball`.
- Essentially never run `build`: it launches everything (all tests, checks, assembly).
- `test` = unit tests (Surefire). Modules with integration tests opt in to `it` (Failsafe) with
  `buildlogic.integration-test-conventions` or `buildlogic.integration-test-module-conventions`.
- In opted-in modules, `it` uses the same source set and `check` runs both tasks.
- Never use `-Ptest.max.retries` to hide failures.
- Do not use `-Pquickly`: it disables tests. To run tests, run `test` (or `it`). For the
  distribution archive or the container image, run the commands in "Common commands".

## Single test: use the exact class name

```bash
# Fast: Gradle resolves the class directly
./gradlew :zeebe-workflow-engine:test --tests ProcessEngineMetricsTest

# Slow on big modules: wildcard forces Gradle to scan and load many test classes
./gradlew :zeebe-workflow-engine:test --tests '*ProcessEngineMetricsTest'
```

Prefer a simple class name or fully qualified name over a leading `*` pattern. On large
modules such as `zeebe/engine`, the wildcard greatly delays test start. Measured wall time for
`ProcessEngineMetricsTest` in `:zeebe-workflow-engine`: simple or fully qualified name about
5s; `'*ProcessEngineMetricsTest'` 16–27s (about 3–4x slower). Use the wildcard only
when the class name is ambiguous.

Run one test case (method) by appending `.methodName`:

```bash
./gradlew :zeebe-workflow-engine:test \
  --tests ProcessEngineMetricsTest.shouldIncreaseProcessInstanceCreatedAtDefaultStartEvent
```

IT classes: same filter on the `it` task.

## Common commands

```bash
./gradlew testClasses                                  # compile all main+test
./gradlew :<project>:compileTestJava                   # compile one project
./gradlew :<project>:test --tests <Class>              # unit test
./gradlew :<project>:it --tests <Class>                # integration test (excludes @Tag("container"))
./gradlew :<project>:dockerIt                          # @Tag("container") tests (builds image first)
./gradlew buildDistball                                # backend-only dist tar (frontend skipped by default)
./gradlew buildDistballZip                             # backend-only dist zip
./gradlew -Pdist.tar.gzip=true buildDistball           # dist tar.gz instead of an uncompressed tar
./gradlew -Pskip.fe.build=false buildDistball          # dist tar incl. frontend build
./gradlew buildDockerImage                             # backend-only image; -Pdocker.image=name:tag
./gradlew -Pskip.fe.build=false buildDockerImage       # image incl. frontend build
./gradlew -p gradle/build-logic test                   # build-logic tests (not run by CI)
```

## Properties

- `-Pcontainer.cli=docker|podman`: CLI for `buildDockerImage`. Default: whichever of the two is
  on `PATH` (docker wins); if neither is, the task fails with a hint to install one.
- `-Pdocker.base=public|hardened`: `BASE` build arg for `camunda.Dockerfile` (default `hardened`;
  pass `public` when you do not have Minimus registry access).
- `-Pdocker.skipBuild`: run `dockerIt` against an externally built `-Pdocker.image` without
  rebuilding the distribution or image.
- `-PuseMavenLocal`: add Maven Local to resolution. Only when needed.
- `-Ptest.max.forks=N`: overrides test JVM forks. The default is `1`, except for
  `:zeebe-workflow-engine:test`, which defaults to `2`. Tests that bind fixed ports can still
  collide when run concurrently.
- `-Ptest.jvm.maxheap=6g` (default `2g`), `-Pparallel.tests`, `-Pjunit.thread.count=N`.
- `-Pjacoco`: JaCoCo coverage for `test` only, report in `build/reports/jacoco/test/`. Off by default.
- `-PincludeSlowTests`, `-PincludePerformanceTests`, `-PincludeStraceTests`,
  `-PincludeRandomTests`.
- `-Perrorprone.patchChecks=Varifier`: opt-in Error Prone Varifier patch mode for `compileJava`
  and `compileTestJava` (the one-off refactor also covers integration tests in the test source set;
  normal builds keep Error Prone off for test sources; tasks below Java 11 are skipped by default;
  override with `-Perrorprone.patchMinRelease=N`; see [`gradle/README.md`](../../../gradle/README.md)).
  Use it after writing Java code to replace eligible explicit local types with `var`; review the
  diff and add explicit type witnesses when inference loses target typing. Scope it to the changed
  module: each run rewrites every eligible local in the targeted projects, including files
  intentionally left with explicit types.
  To check that a commit only replaces explicit local types with `var` (ignoring re-wrapping and
  unused-import removals), run
  `python3 .github/scripts/gradle/check_var_only_diff.py <commit>` (defaults to `HEAD`; see
  [`gradle/README.md`](../../../gradle/README.md#error-prone-patch-mode)).
- Build and configuration caches are on. Check `UP-TO-DATE` / `FROM-CACHE` with `--info`.
  Some tasks need `--no-configuration-cache` (e.g. `writeDistDependencyReport`).

## Gotchas

- Frontend builds are skipped by default; pass `-Pskip.fe.build=false` to build them (wired to
  each webjar's `jar` task). An archive or image built without `-Pskip.fe.build=false` is not
  frontend-complete: do not ship it.
- Parity checks against Maven need the Maven ZIP built from the same revision.
- The build logs only failed tests, not passed ones. If the `test` task ran (not `UP-TO-DATE` or
  `FROM-CACHE`), `BUILD SUCCESSFUL` with no test output means the tests passed. To confirm a
  filter matched, check `tests="N"` in `<project>/build/test-results/test/TEST-*.xml`. These
  reports can be left over from an earlier run if the task did not execute.
- Rerunning the same test with unchanged inputs is `UP-TO-DATE` and does nothing. Add `--rerun`
  to force only that task, not its dependencies, so compile tasks stay up to date:
  `./gradlew :<project>:test --tests <Class> --rerun`.
- Add `-i` to see test standard output. Each test's output starts with a header such as
  `ProcessEngineMetricsTest > shouldTrackActiveProcessInstanceGauge STANDARD_OUT`. It also prints
  Gradle's own `INFO` logs, so the output is noisy: filter it (e.g. `| grep ...`) or send it to a
  file. Alternative without `-i`: the `<system-out>` element of
  `<project>/build/test-results/test/TEST-*.xml` holds the same test output, for the whole class.
