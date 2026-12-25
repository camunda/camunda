---
paths:
- "zeebe/exporter-filter/**"
- "optimize/backend/src/main/java/io/camunda/optimize/service/importing/zeebe/**"
- "optimize/backend/src/main/java/io/camunda/optimize/service/importing/engine/service/zeebe/**"
- "optimize/backend/src/main/java/io/camunda/optimize/dto/zeebe/**"
---

# Optimize importer ↔ exporter filter coupling

`OptimizeModeFilter` (`zeebe/exporter-filter/src/main/java/io/camunda/zeebe/exporter/filter/`)
limits which Zeebe records the ES/OS exporter writes to its own indices when the exporter setting
`index.optimizeModeEnabled` is on (the default). That is an exporter setting: it does not depend on
whether Optimize is deployed or running. The Optimize Zeebe importer only imports what the exporter
has written, so records the filter drops never reach Optimize, and nothing fails. Optimize just has
no data.

Optimize is not the only reader of the exported indices. Operate and Tasklist before 8.8 and Zeebe
Analytics (SaaS) read them too. Don't decide what gets exported from Optimize's needs alone:
consider those consumers where they are relevant.

- If the importer starts reading a new value type or intent, add it to `OptimizeModeFilter` and
  `OptimizeModeFilterTest` in the same PR.
- If you remove or narrow a value type or intent in `OptimizeModeFilter`, first check
  `optimize/backend/.../service/importing/zeebe/` (fetchers, handlers, mediators) and the
  `dto/zeebe/` record DTOs for anything that still reads it.
- Mention the other side in the PR description so both owners review it.

