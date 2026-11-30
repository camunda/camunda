---
paths:
- "zeebe/exporter-filter/**"
- "optimize/backend/src/main/java/io/camunda/optimize/service/importing/zeebe/**"
- "optimize/backend/src/main/java/io/camunda/optimize/service/importing/engine/service/zeebe/**"
- "optimize/backend/src/main/java/io/camunda/optimize/dto/zeebe/**"
---

# Optimize importer ↔ exporter filter coupling

`OptimizeModeFilter` (`zeebe/exporter-filter/src/main/java/io/camunda/zeebe/exporter/filter/`)
decides which Zeebe records the ES/OS exporter writes when Optimize mode is on. The Optimize Zeebe
importer can only import what that filter lets through. Records it filters out never reach the
indices, and nothing fails. Optimize just has no data.

- If the importer starts reading a new value type or intent, add it to `OptimizeModeFilter` and
  `OptimizeModeFilterTest` in the same PR.
- If you remove or narrow a value type or intent in `OptimizeModeFilter`, first check
  `optimize/backend/.../service/importing/zeebe/` (fetchers, handlers, mediators) and the
  `dto/zeebe/` record DTOs for anything that still reads it.
- Mention the other side in the PR description so both owners review it.

