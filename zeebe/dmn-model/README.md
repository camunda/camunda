# Camunda DMN model API

A Java API to read, write, and validate DMN models. It supports DMN 1.1 to 1.5 and is built on
the XML model API (`zeebe/xml-model`).

## Origin and modifications

This module is a fork of `org.camunda.bpm.model:camunda-dmn-model` from Camunda 7. Camunda 7
Community Edition reached end of life, its repository is archived, and `7.24.0` is the last release
on Maven Central, so bugs in that artifact can no longer be fixed upstream.

The sources were copied from
[`model-api/dmn-model`](https://github.com/camunda/camunda-bpm-platform/tree/7.24.0/model-api/dmn-model)
at tag `7.24.0` (commit `2d8b7ed86ba912991613a99eea25ce7c486604d9`). The copied files were then
modified: formatted with Google Java Format, adjusted to pass checkstyle on Java 8, and updated
with bug and security fixes recorded in this repository's git history.

## Coordinates and compatibility rules

This module is published under its original coordinates (`org.camunda.bpm.model:camunda-dmn-model`)
at the Camunda 8 version, keeping the `org.camunda.bpm.model.dmn` packages. Keeping the original
coordinates lets Maven and Gradle deduplicate the artifact to a single jar when Camunda 7 and
Camunda 8 appear on the same classpath. It is intentionally omitted from `camunda-bom` so Camunda
7's BOM stays in control for C7+C8 applications. `parent/pom.xml` and `zeebe/dmn/build.gradle.kts`
still exclude `org.camunda.bpm.model:*` from `dmn-scala` (`dmn-engine`) so `zeebe-dmn`'s flattened
POM does not expose both `7.24.0` and `8.x` to downstream Maven `dependencyConvergence` checks.

Until the packages and coordinates are renamed in a future major release
([#69868](https://github.com/camunda/camunda/issues/69868)), the following rules apply (see
[ADR 001](../../docs/adr/001-fork-camunda-7-model-apis.md)):

- **API frozen to `7.24.0` for now:** strict RevAPI (`revapi.json`) fails the build on both
  breaking changes and public API additions. Unlike `camunda-xml-model` (which is effectively
  frozen long-term), `camunda-dmn-model` may need API evolution later for DMN 1.6+ or custom
  properties; doing so requires resolving the external `dmn-scala` dependency first (for example,
  moving `dmn-scala` into this monorepo).
- **Invisible fixes only:** changes must be limited to bug and security fixes that callers cannot
  observe as API changes.
- **Stock `7.24.x` compatibility:** Camunda 8 callers must keep working when a C7+C8 application
  resolves stock `7.24.x` instead of `8.x`.
- **No cleanup refactors:** keep the code close to `7.24.0` so upstream security fixes stay easy
  to port.

