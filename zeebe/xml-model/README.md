# Camunda XML model API

A Java API to read, write, and validate XML documents as typed models. The BPMN model
(`zeebe/bpmn-model`) and the DMN model (`zeebe/dmn-model`) are built on top of it.

## Origin and modifications

This module is a fork of `org.camunda.bpm.model:camunda-xml-model` from Camunda 7. Camunda 7
Community Edition reached end of life, its repository is archived, and `7.24.0` is the last release
on Maven Central, so bugs in that artifact can no longer be fixed upstream.

The sources were copied from
[`model-api/xml-model`](https://github.com/camunda/camunda-bpm-platform/tree/7.24.0/model-api/xml-model)
at tag `7.24.0` (commit `2d8b7ed86ba912991613a99eea25ce7c486604d9`). The copied files were then
modified: formatted with Google Java Format, adjusted to pass checkstyle on Java 8, and updated
with bug and security fixes recorded in this repository's git history.

## Coordinates and compatibility rules

This module is published under its original coordinates (`org.camunda.bpm.model:camunda-xml-model`)
at the Camunda 8 version, keeping the `org.camunda.bpm.model.xml` packages. Keeping the original
coordinates lets Maven and Gradle deduplicate the artifact to a single jar when Camunda 7 and
Camunda 8 appear on the same classpath. It is intentionally omitted from `camunda-bom` so Camunda
7's BOM stays in control for C7+C8 applications while Camunda 8-only users still get this fork
transitively through `zeebe-bpmn-model`.

Until the packages and coordinates are renamed in a future major release
([#69868](https://github.com/camunda/camunda/issues/69868)), the following rules apply (see
[ADR 001](../../docs/adr/001-fork-camunda-7-model-apis.md)):

- **API frozen to `7.24.0`:** `camunda-xml-model` is effectively frozen to bug and security fixes
  only. Strict RevAPI (`revapi.json`) fails the build on both breaking changes and public API
  additions (excluding provided-scoped test helpers under `org.camunda.bpm.model.xml.test.*`).
- **Invisible fixes only:** changes must be limited to bug and security fixes that callers cannot
  observe as API changes.
- **Stock `7.24.x` compatibility:** `zeebe-bpmn-model` and other Camunda 8 callers must keep
  working when a C7+C8 application resolves stock `7.24.x` instead of `8.x`.
- **No cleanup refactors:** keep the code close to `7.24.0` so upstream security fixes stay easy
  to port.

