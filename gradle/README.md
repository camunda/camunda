# Experimental Gradle build

The Gradle build is an experimental parallel path for local development and parity checks. **Maven
remains authoritative** for module behavior, dependency versions, tests, publication, and distribution
contents. Gradle publication is not authorized. When behavior differs, use Maven as the reference.

The focused Gradle job in Unified CI compiles production and test classes, packages the
distribution, and compares its JAR inventory with Maven. A separate non-blocking job in
`.github/workflows/gradle-ci.yml` runs the Gradle unit-test suite. Maven remains the application-test
and landing-gate path; see
[ADR 001](../docs/adr/gradle/001-gradle-experimental-ci-integration.md).

Run all commands below from the repository root.

## Compile and test

```bash
# Compile production and test classes in the active Gradle projects
./gradlew testClasses

# Compile test sources for one project
./gradlew :camunda-search-client:compileTestJava

# Run unit tests (the Surefire equivalent)
./gradlew :camunda-search-client:test

# Run integration tests (the Failsafe equivalent)
./gradlew :zeebe-atomix-cluster:it
```

Modules without integration tests have a no-op `it` task so CI can reuse the same module lists
for unit and integration tests. When adding a module's first
integration test, apply `id("buildlogic.integration-test-conventions")` in its `plugins` block;
otherwise `testClasses` fails its `verifyIntegrationTestOptIn` check. The convention keeps `IT*`,
`*IT`, and `*ITCase` classes out of `test`, runs them in `it` from the same test source set, and
adds `it` to `check`. Dedicated QA suites use
`buildlogic.integration-test-module-conventions` because their Maven parent skips Surefire and runs
both class-name patterns in Failsafe. This includes `qa/util` and `zeebe/qa/util`, whose Maven QA
parents skip Surefire and run every test class through Failsafe.

Target a test with Gradle's native filter on either task:

```bash
./gradlew :camunda-search-client:test \
  --tests 'io.camunda.search.client.SomeTest'
./gradlew :zeebe-atomix-cluster:it \
  --tests 'io.atomix.raft.zeebe.ZeebeIT'
```

`-Pquickly` is a fast development option. It omits Optimize projects from the Gradle project graph
and disables test execution and Spotless tasks. The `testClasses` task still compiles test code
without running tests. Frontend builds are already skipped by default without changing the active
project graph.

## Java checks

`javaChecks` mirrors part of the Maven `Java Checks` CI job. It runs Checkstyle (main and test
sources), SpotBugs, and compiles main and test classes (Error Prone and NullAway run as part of
`compileJava`).

```bash
# Whole monorepo
./gradlew javaChecks

# One module
./gradlew :zeebe-journal:javaChecks
```

The checks reuse the Maven configuration: `build-tools/src/main/resources/check/.checkstyle.xml`
and the SpotBugs filters in `build-tools/src/main/resources/spotbugs`.
A module's own `spotbugs/spotbugs-exclude.xml` is applied on top of the shared exclude filter, as in
Maven. The Checkstyle and SpotBugs versions come from `parent/pom.xml`. SpotBugs runs the engine
that the Maven plugin bundles, which can be older than `version.spotbugs`.

All of these tasks are cacheable, so with `--build-cache` a repeated run only redoes the modules
that changed. `-Pquickly` skips them, like Maven's `-Dquickly`.

`javaChecks` does not cover everything the Maven job does:

- Spotless is not part of it. Maven runs it in a separate job, and Gradle has `spotlessCheck`.
- The license header check (`license-maven-plugin`) is not ported yet.
- Dependency analysis (`maven-dependency-plugin:analyze-only`) has no Gradle equivalent yet.
- The Maven Enforcer rules (`requireMavenVersion`, `banDuplicatePomDependencyVersions`,
  `dependencyConvergence`) are not ported. Gradle dependency resolution and the version catalog
  cover the dependency rules.

### Error Prone patch mode

The Gradle build has an opt-in Error Prone Varifier patch mode for replacing eligible explicit local
types with `var`:

```bash
./gradlew :zeebe-scheduler:compileJava -Perrorprone.patchChecks=Varifier
```

Normal builds run Error Prone only on `compileJava`, not on test sources. The opt-in patch mode is
the exception: `-Perrorprone.patchChecks=Varifier` temporarily enables Error Prone on both
`compileJava` and `compileTestJava` so this one-off refactor also covers test sources, including
integration tests compiled from the test source set. It is off by default, so normal builds never
rewrite sources or run Error Prone on tests. Tasks targeting a language level below the configured
minimum are skipped: the default minimum is Java 11 (override with
`-Perrorprone.patchMinRelease=N`); Varifier itself needs at least Java 10 for `var`. Custom tool or
code-generation compile tasks are not patched. There is no Maven equivalent yet.

To convert all eligible locals in the active projects:

```bash
./gradlew testClasses -Perrorprone.patchChecks=Varifier
```

Patch mode rewrites every eligible local in the targeted projects on each run and has no memory of
files intentionally left with explicit types. Prefer targeting the module(s) you changed rather than
running it across the whole build, and review the diff afterwards. Where `var` changes the inferred
type, add an explicit type witness (for example `Map.<String, Object>of(...)` or
`List.<T>of(...)`) or keep the explicit type. Generic factory calls such as `List.of`, `Map.of` and
`Set.of` are common cases, but casts and mixed-value factories can also lose target typing.

To verify that a commit (or PR commit) only replaces explicit local types with `var`, use
`.github/scripts/gradle/check_var_only_diff.py`. It ignores re-wrapping and unused-import removals:

```bash
python3 .github/scripts/gradle/check_var_only_diff.py <commit>
python3 .github/scripts/gradle/check_var_only_diff.py  # defaults to HEAD
```

## Packaging and frontend assets

```bash
# Backend-only archives: frontend assets are not built unless asked for
./gradlew buildDistball      # alias for :camunda-zeebe:distTar
./gradlew buildDistballZip   # alias for :camunda-zeebe:distZip
./gradlew -Pdist.tar.gzip=true buildDistball   # tar.gz instead of an uncompressed tar

# Archive with fresh frontend assets
./gradlew -Pskip.fe.build=false :camunda-zeebe:distZip

# Container image from the distribution tar (default tag camunda/camunda:current-test).
# distTar is uncompressed. Carries no frontend assets unless -Pskip.fe.build=false is passed.
# Add -Pdocker.base=public when you do not have access to the Minimus base image registry.
# Uses docker or podman, whichever is on PATH (docker wins); force one with -Pcontainer.cli=podman.
# Fails with a hint if neither CLI is installed.
./gradlew buildDockerImage -Pdocker.image=camunda/camunda:my-tag
./gradlew buildDockerImage -Pskip.fe.build=false -Pdocker.image=camunda/camunda:my-tag
```

Always qualify the task with its project: an unqualified `./gradlew distTar` also runs
`:camunda-optimize:distTar` and builds Optimize.

Tests that run against the locally built Camunda container image carry `@Tag("container")`. In
modules that apply `buildlogic.docker-image-test-conventions` (`schema-manager`, `qa/testcontainer`,
`qa/acceptance-tests`, `zeebe/qa/integration-tests`, `zeebe/qa/update-tests`) and in `dist`:

- `test` and `it` (and therefore `check`) exclude `@Tag("container")`, so regular test runs stay
  fast and never trigger `distTar` or `buildDockerImage`.
- `dockerIt` runs only `@Tag("container")` tests against the image built by
  `:camunda-zeebe:buildDockerImage` (`-Pdocker.image`, default `camunda/camunda:current-test`) and
  reruns when the image id changes. Pass `-Pdocker.skipBuild=true` to run `dockerIt` against an
  already-built image without rebuilding the distribution or image (for example in CI).

```bash
# Container tests for a module (builds the image first)
./gradlew :camunda-schema-manager:dockerIt -Pdocker.base=public

# Container tests against a prebuilt image
./gradlew :camunda-schema-manager:dockerIt -Pdocker.skipBuild=true -Pdocker.image=camunda/camunda:current-test

# Zeebe smoke tests: in-JVM subset without Docker/Podman, container subset via dockerIt
./gradlew :zeebe-qa-integration-tests:it -Psmoke-test
./gradlew :zeebe-qa-integration-tests:dockerIt -Psmoke-test
```

Frontend builds are skipped by default because most local builds and container tests only exercise
the backend. Pass `-Pskip.fe.build=false` to build them (including when invoking a frontend task
such as `npmBuild`, `npmTest`, or `yarnBuild` directly); when enabled, each webjar's `jar` task
builds its frontend assets automatically. An archive or image built without `-Pskip.fe.build=false`
is **not frontend-complete** and must not be treated as a user-ready distribution.

For backend parity, the dependency manifest and archive can be built with:

```bash
./gradlew --console=plain --parallel \
  testClasses :camunda-zeebe:distZip
./gradlew --no-configuration-cache --console=plain \
  :camunda-zeebe:writeDistDependencyReport
python3 .github/scripts/gradle/compare-dist.py \
  dist/build/distributions/camunda-zeebe-*.zip \
  dist/target/camunda-zeebe-*.zip \
  --gradle-manifest dist/build/reports/dist-dependencies.json
```

The Maven ZIP in `dist/target/` must be produced from the **same source and POM revision** as the
Gradle archive. If needed, build it with Maven before comparing:

```bash
./mvnw -pl dist -am package -DskipTests -DskipChecks \
  -PskipFrontendBuild -Dskip.fe.build
```

The comparator checks the versioned ZIP root and bundled JAR names and versions. It does not compare
all archive file contents, scripts, or file permissions. Its successful result is an inventory parity
signal, not byte-for-byte distribution equivalence. The Gradle manifest allows the comparator to
apply the documented policy for transitive patch-version differences.

## Useful properties

- `-Pskip.fe.build` (default `true`) disables frontend npm/yarn tasks while keeping the active
  project graph. Pass `-Pskip.fe.build=false` to build them.
- `-Pquickly` omits Optimize projects and disables tests and Spotless.
- `-Perrorprone.patchChecks=Varifier` runs Varifier in patch mode on `compileJava` and
  `compileTestJava` (see [Error Prone patch mode](#error-prone-patch-mode)); off by default.
- `-Perrorprone.patchMinRelease=N` sets the minimum Java language level for patch mode; default
  `11`.
- `-PuseMavenLocal` adds Maven Local to dependency resolution when explicitly needed.
- `-Ptest.max.forks=N` overrides the number of Gradle test JVM forks. The default is `1`, except
  for `:zeebe-workflow-engine:test`, which defaults to `2`. `SocketUtil` coordinates dynamically
  allocated ports across test JVMs. Tests that bind fixed ports must still avoid collisions when
  run concurrently.
- `-Ptest.max.retries=N` sets the maximum retries for failed tests; default is `0`. Do not use
  retries to hide a test failure.
- `-Pparallel.tests` enables JUnit parallel execution for tests that opt in with their execution
  mode.
- `-Pjunit.thread.count=N` sets the fixed JUnit parallelism; default is `2` when parallel tests
  are enabled.
- `-Ptest.jvm.maxheap=SIZE` sets the test JVM maximum heap, for example
  `-Ptest.jvm.maxheap=6g`. The default is `2g`; without it Gradle forks test workers with `512m`.
  A module whose suite needs more sets `maxHeapSize` under the same guard, so this property still
  overrides it.
- `-Pjacoco` enables JaCoCo coverage for `test`; the `jacocoTestReport` finalizer writes XML/HTML to
  `build/reports/jacoco/test/`. `it` is not instrumented. Off by default.
- `-PincludeSlowTests` includes tests normally excluded as slow.
- `-PincludePerformanceTests` includes performance-tagged tests.
- `-PincludeStraceTests` includes strace-tagged tests.
- `-PincludeRandomTests` selects randomized tests and uses the configured randomized-test counts.

The repository enables the Gradle build cache and configuration cache in `gradle.properties`.
The Gradle CI workflow persists the build cache between runs, including cacheable `Test` task
outputs. To diagnose task caching, repeat a task with `--info` and inspect whether Gradle reports
`UP-TO-DATE` or `FROM-CACHE`. To inspect configuration-cache problems, run the same task twice with
`--configuration-cache --configuration-cache-problems=warn --info` and check for cache reuse and
reported incompatibilities. Some tasks or callers still disable the configuration cache; for
example, the distribution dependency report command above uses `--no-configuration-cache`. Keep
that workaround until the task and its callers have been verified together.

## Build-logic tests and fixtures

The convention and task implementation tests live in
`gradle/build-logic/conventions/src/test/kotlin/`; their TestKit fixtures live in
`gradle/build-logic/conventions/src/test/resources/fixtures/`. `gradle/build-logic` is an included
build holding the convention plugins (`conventions`) and the shared Maven POM resolver
(`pom-resolution`). Run all of its tests with:

```bash
./gradlew -p gradle/build-logic test
```

Run only the convention tests, or a single test class or method, with:

```bash
./gradlew -p gradle/build-logic :conventions:test
./gradlew -p gradle/build-logic :conventions:test \
  --tests 'buildlogic.DistributionPackagingTest'
./gradlew -p gradle/build-logic :conventions:test \
  --tests 'buildlogic.DistributionPackagingTest.<methodName>'
```

These tests are not part of the root build's `test` or `testClasses` tasks. Unified CI runs them
in the `Gradle / Build Logic Tests` job when `gradle/build-logic/**`, `gradle/wrapper/**`, or
`parent/pom.xml` changes, and on CI-definition changes; run them locally after changing anything
under `gradle/build-logic/`.

To add a build-logic regression fixture, add a small isolated project under
`gradle/build-logic/conventions/src/test/resources/fixtures/<fixture-name>/`. Add a JUnit test under
`gradle/build-logic/conventions/src/test/kotlin/` that copies the fixture to a temporary directory, starts it with
`GradleRunner` and `withPluginClasspath()`, and asserts task outcomes or generated files. Keep the
fixture offline and scoped to the behavior under test; avoid depending on the full monorepo project
graph when a minimal project can reproduce the contract.
