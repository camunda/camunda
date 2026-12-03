# Fork Camunda 7 XML and DMN model APIs under their original coordinates

**DRI**: Mustafa Dagher

**Owner**: `@camunda/core-features`

**Status**: Proposed

**Purpose**: Record why `camunda-xml-model` and `camunda-dmn-model` are forked into this monorepo
under their original `org.camunda.bpm.model` coordinates, the compatibility rules that keep them
safe for mixed Camunda 7 and Camunda 8 classpaths, and the conditions for exiting this state.

**Audience**: Engineers working on Zeebe, clients, Camunda Process Test, Optimize, migration
tooling, and release engineering.

## Context

Camunda 8 depends on `org.camunda.bpm.model:camunda-xml-model` and `camunda-dmn-model` across
`zeebe-bpmn-model`, `zeebe-dmn`, `zeebe-workflow-engine`, `zeebe-exporter-common`,
`camunda-client-java` (transitively), Camunda Process Test, and Optimize.

Camunda 7 Community Edition reached end of life, its repository (`camunda/camunda-bpm-platform`) is
archived, and `7.24.0` is the last release on Maven Central. Camunda 7 Enterprise Edition continues
shipping `7.24.N-ee` from a private maintenance repository, but those artifacts are not on Maven
Central and their XML/DMN model sources have not changed since `7.24.0`.

Several concurrency and memory bugs remain unfixable without owning the model library code, even
with the workaround lock in `BpmnModelInstanceImpl` (#66707):

- **DMN thread-safety race**: `DmnModelInstanceImpl` does not override `registerGenericType`, and
  `dmn-scala` parses through the shared static `Dmn.INSTANCE` builder.
- **Unlocked reads**: threads read shared plain `HashMap` instances in `ModelImpl` while another
  thread registers a new generic type.
- **Unbounded reference-list growth**: every newly registered unknown extension element rebuilds
  the model and appends duplicate references to existing lists.
- **`XmlQName` race and future CVEs**: unsynchronized prefix caching in `XmlQName` and any future
  security vulnerability in the XML/DMN model code cannot be fixed upstream on Maven Central.

At the same time, real applications combine Camunda 7 and Camunda 8 on a single classpath (for
example, `data-migrator` in `camunda-7-to-8-migration-tooling`, which combines C7 `7.24.11-ee` and
C8 `8.11.0-SNAPSHOT`). Because `org.camunda.bpm.model.xml.*` is exposed in `zeebe-bpmn-model`'s
public API and `dmn-scala` compiles against `org.camunda.bpm.model.dmn.*`, the forked packages
cannot be renamed without a breaking major-version change.

## Decision

### D1. Fork into `zeebe/xml-model` and `zeebe/dmn-model` with original coordinates

Fork `camunda-xml-model` and `camunda-dmn-model` from Camunda 7 `7.24.0` into `zeebe/xml-model` and
`zeebe/dmn-model`, owned by `@camunda/core-features` (enforced via root `CODEOWNERS` and
`.codeowners`).

Publish both modules under their **original Maven coordinates**:

- `org.camunda.bpm.model:camunda-xml-model`
- `org.camunda.bpm.model:camunda-dmn-model`

Version them with the Camunda 8 monorepo (`8.11.0-SNAPSHOT` / `8.11.0` onward). Because the group
and artifact IDs match upstream, Maven and Gradle treat them as a single artifact in two versions
and place exactly one jar on the classpath, eliminating duplicate-jar / split-package hazards.

### D2. Omit from `camunda-bom`; manage in `parent/pom.xml`

Do **not** list `camunda-xml-model` or `camunda-dmn-model` in `bom/pom.xml` (`camunda-bom`).
Otherwise, a C7+C8 application importing both BOMs would get whichever BOM appears first. Without
an entry in `camunda-bom`:

- **Maven C7+C8 users** keep C7's BOM or direct dependency version (`7.24.N-ee`) via nearest-wins.
- **Maven C8-only users** resolve our `8.x` fork transitively through `zeebe-bpmn-model` or
  `zeebe-dmn`. (Users who explicitly pin `org.camunda.bpm.model:camunda-xml-model:7.24.0` will
  silently stay on the archived jar until they remove the pin; document this in release notes.)
- **Gradle C7+C8 users** get our `8.x` fork via Gradle's highest-version-wins resolution
  (`8.11.0 > 7.24.N-ee`), unless they force a C7 version (for example with `strictly`). Strict API
  compatibility (D3) keeps `8.x` safe for C7 callers; document this behavior in release notes.

Manage both artifacts at `${project.version}` in `parent/pom.xml` for monorepo builds, and keep the
`org.camunda.bpm.model:*` exclusion on `dmn-engine` in `parent/pom.xml` and
`zeebe/dmn/build.gradle.kts` so `zeebe-dmn`'s flattened POM does not expose both `7.24.0` (via
`dmn-engine`) and `8.x` to downstream Maven `dependencyConvergence` checks.

### D3. Enforce strict 7.24.0 API compatibility via RevAPI

Because mixed C7+C8 builds may resolve either `7.24.x` or `8.x`, compatibility must hold in both
directions: C7 callers must run on `8.x` without breaking, and C8 callers must never reference an
API missing from `7.24.x`.

Both modules run `revapi-maven-plugin` during `verify` with:

- `<oldVersion>7.24.0</oldVersion>` set directly in plugin configuration (not
  `${backwards.compat.version}`, which the release workflow updates reactor-wide on minor
  releases).
- `<failCriticality>documented</failCriticality>` so **both** breaking changes **and** public API
  additions fail the build.
- `revapi.versions` omitted from the pipeline so the `7.24.0 -> 8.x` major version jump does not
  silence breaking changes.
- Provided-scoped test helpers (`org.camunda.bpm.model.xml.test.*`) excluded in
  `zeebe/xml-model/revapi.json` so test-helper maintenance (such as migrating to JUnit 5) is not
  blocked.

### D4. Freeze policy, behavioral compatibility, and security watch

- **XML vs DMN freeze policy**: `camunda-xml-model` is effectively frozen to bug and security fixes
  only. `camunda-dmn-model` is frozen *for now* while published under `org.camunda.bpm.model` and
  while `dmn-scala` lives in an external repository; evolving it for DMN 1.6+ or custom properties
  requires resolving the `dmn-scala` dependency first (D5).
- **Minimal diff**: only bug and security fixes that callers cannot observe as API changes are
  allowed; avoid cleanup refactors so upstream fixes stay easy to port.
- **Behavioral compatibility trade-off**: RevAPI checks binary and source signatures, not runtime
  behavior. While both modules remain bug-fix-only, keeping the upstream C7 `7.24.0` unit test
  suites running alongside `data-migrator`'s CI against `8.11.0-SNAPSHOT` provides sufficient
  coverage without maintaining a dedicated classpath-order CI matrix. Revisit if `camunda-dmn-model`
  leaves bug-fix-only mode.
- **Vulnerability scanner blind spot**: publishing `org.camunda.bpm.model:*` at `8.11.0` creates a
  semver false negative in scanners like Snyk and Dependabot — an advisory for `< 7.24.x` evaluates
  `8.11.0 >= 7.24.x` as already fixed. Because `camunda-bpm-platform-maintenance` is managed
  externally (Camunda does not edit it directly), any C7 model security fixes are tracked through
  Camunda's security advisory and vulnerability triage process and ported manually to this fork.

### D5. Exit path and `dmn-scala` prerequisite

The long-term exit is renaming the packages and coordinates to `io.camunda` in a future major
release (tracked in [#69868](https://github.com/camunda/camunda/issues/69868)).

Before either evolving the DMN model API (for example, DMN 1.6+ or custom properties) or renaming
coordinates in `#69868`, move `dmn-scala` (and potentially `feel-scala`) into this monorepo so
Camunda 8 and `dmn-scala` do not form a circular release dependency.

## Alternatives considered

- **Publish under new `io.camunda` coordinates (`zeebe-xml-model` / `zeebe-dmn-model`)**: keeps
  the `org.camunda.bpm.model.*` packages under different Maven coordinates, placing two copies of
  the same classes on C7+C8 classpaths (`data-migrator`) and requiring exclusions and runtime
  guardrails.
- **Fork only for broker, exporters, and Optimize (fallback)**: keeps `zeebe-bpmn-model`, clients,
  and CPT on `7.24.0`, but splits the monorepo across two classpaths where tests run against a
  different jar than production. Kept only as a fallback if publishing `org.camunda.bpm.model:*`
  from the monorepo is blocked by EngOps / Maven Central constraints.
- **Do not fork**: leaves the DMN race, unlocked reads, growing reference lists, `XmlQName` race,
  and future CVEs unfixable.
- **Wait for a CVE**: leaves known concurrency bugs unfixed and forces the same packaging decision
  under incident pressure.
- **Separate repository**: adds release ceremony and duplicates CI infrastructure without solving
  the coordinate or classpath problem.

