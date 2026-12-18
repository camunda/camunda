# Pom Changes That Break Gradle Parity

Catalog of Maven `pom.xml` edits that commonly break the Gradle build (including tests),
grouped by what changed in the pom. Check this list first when a Gradle failure follows a
pom-only commit — the Gradle side almost never auto-picks-up a pom change.

## Dependency graph changes

- **Missing internal module dep** — new `<dependency>` on a reactor module (`io.camunda:*`)
  has no matching `project(":...")` line in the Gradle module's `build.gradle.kts`.
  Symptom: `cannot find symbol` for a class that clearly exists in another module.
- **Missing external lib** — new third-party `<dependency>` has no version-catalog entry
  (`libs.versions.toml` / `settings.gradle.kts` catalog) and no `implementation(libs...)` line.
- **Missing direct consumer dependency** — Gradle `implementation()` is absent from a consumer's
  compile classpath, while Maven compile dependencies are normally transitively available there.
  If consumer source imports a class that Maven supplied transitively, add that external or reactor
  dependency directly to the consumer and choose `api()` versus `implementation()` from the
  consumer's own public API. Do not make the provider's dependency `api()` just to preserve an
  accidental transitive compile path.
- **Wrong `api()` vs `implementation()`** — Maven has no compile/api split. Use Gradle `api()`
  only when the dependency's classes cross the module boundary through public/protected method
  parameters or return types, fields, constructors, thrown types, generic bounds, implemented
  interfaces, superclasses, or consumer-resolved annotations. If the dependency is used only by
  implementation code, including code in other packages within the same module, use
  `implementation()`. A direct Maven compile dependency or a currently-working transitive path is
  not enough evidence for `api`; inspect the exposed signatures and downstream consumers. `api()`
  when the dependency should stay internal leaks it to consumers (see the optional-dependency
  section in SKILL.md).
  **Cache-invalidation cost:** `api()` puts the dep on every consumer's compile classpath, so
  a version bump or change in that dep invalidates the *compile* task (and build-cache entry)
  of every downstream module, not just the declaring one. Wiring a dep as `api` when
  `implementation` would suffice fans out cache misses/recompiles across the whole dependent
  graph — mis-scoping is a build-cache-effectiveness regression, not just an over-exposure risk.
- **Missing dependency from Maven scope/ordering quirks** — Maven's nearest-wins + declaration
  order can resolve a transitive differently than Gradle's conflict resolution. A version bump
  or reordering in one pom changes what wins the conflict in Maven but not in Gradle (or vice
  versa), producing a version mismatch or a missing class at runtime only. Diagnose with
  `compare-module-deps.py --versions` and `./mvnw dependency:tree`.
- **Removed/changed `<exclusions>`** — a new or changed exclusion block in the pom has no
  matching `exclude(group = ..., module = ...)` on the Gradle side, so Gradle pulls in a
  transitive Maven deliberately drops (or the reverse, if the exclusion was removed).
- **`<optional>true</optional>` added/removed** — needs the `compileOnly` +
  `testImplementation` + `OptionalDependenciesPomAction` treatment on the Gradle side (see
  SKILL.md's optional-dependency section). Easy to miss because Maven needs zero extra wiring.
- **`test-jar` goal added/removed** — a module newly emitting or consuming a `*-tests.jar`
  needs `buildlogic.test-jar-conventions` (producer) and
  `testImplementation(project(":x", configuration = "tests"))` (consumer) — see SKILL.md.
- **New reactor module** — a new `<module>` in a parent pom needs a matching `include(...)` in
  `settings.gradle.kts`, or the module silently doesn't exist in Gradle.

## Version / property changes

- **Inline `<version>` or `<properties>` bump** — the version catalog reads versions via
  `pomVersion("version.X")` from `parent/pom.xml` properties. A version bumped **inline** in a
  module pom (not through a property) has no catalog source and Gradle keeps building against
  the old (or hardcoded) version — silent skew, not a build failure. See "Required: no free
  library versions" in SKILL.md.
- **BOM / `dependencyManagement` import version bump** — if the BOM version is pinned
  separately in the Gradle catalog rather than derived via `pomVersion`, a pom-side BOM bump
  doesn't propagate and dependency versions silently diverge between the two builds.

## Test-configuration changes

- **Surefire/Failsafe include/exclude pattern changes** — Maven's `<includes>`/`<excludes>`
  in `maven-surefire-plugin` / `maven-failsafe-plugin` config must stay mirrored by the
  Gradle `test`/`it` task filters (`IT*`, `*IT`, `*ITCase` split). A pattern change on the
  Maven side with no matching edit on the Gradle side causes tests to run in the wrong task
  (or not at all). The `test`/`it` split only exists in modules that opt in with
  `buildlogic.integration-test-conventions` (or `buildlogic.integration-test-module-conventions`
  for IT-only modules). A module with IT-named tests but no such plugin fails its
  `verifyIntegrationTestOptIn` check (wired into `testClasses`) instead of silently running them
  in `test`, so apply the plugin when adding the first IT class.
- **JVM args / system properties in surefire config** — `<argLine>`, `<systemPropertyVariables>`
  changes need mirroring into the Gradle `test`/`it` task's `jvmArgs`/`systemProperty(...)`.
  Easy to miss for CI-only properties (heap size, temp dir, feature flags) — the test passes
  locally but fails or behaves differently in Gradle CI.
- **`forkCount`/parallelism changes** — Maven `forkCount`/`reuseForks` tuning doesn't
  automatically map to Gradle `maxParallelForks`. A concurrency change made for Maven's fork
  model can leave Gradle over- or under-parallelized for the runner's CPU/memory budget,
  causing CI-only OOMs or timeouts that don't reproduce locally.

## Code generation / resource changes

- **New codegen input (OpenAPI spec, SBE schema, protobuf, templated resource)** — Maven
  plugin config changes (new spec file, new template placeholder) need a matching update to
  the Gradle `GenerateTask`/`Sync`+`filterMavenResources` equivalent in the module build — see
  [maven-plugin-equivalents.md](maven-plugin-equivalents.md). A new placeholder token with no
  Gradle-side substitution ships the literal placeholder string into the built resource.

## CI-environment-shaped failures (not a pom diff, but pom-adjacent)

- **Runner concurrency/parallelism misconfigured** — wrong `-T` / `maxParallelForks` /
  matrix shard count for the runner's actual core count causes flaky OOM or timeout failures
  that look like product bugs but are resource starvation.
