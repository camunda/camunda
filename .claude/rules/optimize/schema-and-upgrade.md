---
paths:
- "optimize/util/optimize-commons/src/main/java/io/camunda/optimize/service/db/schema/**"
- "optimize/util/optimize-commons/src/main/java/io/camunda/optimize/service/db/es/schema/**"
- "optimize/util/optimize-commons/src/main/java/io/camunda/optimize/service/db/os/schema/**"
- "optimize/upgrade/**"
---

# Optimize index schema changes and upgrades

Every index class exposes `getVersion()`, and the version is part of the physical index name
(`OptimizeIndexNameService`). Existing installations only get schema changes through the upgrade
module, `optimize/upgrade`.

- If you add an index, change a mapping, bump an index `VERSION` or delete an index, add the
  matching step (`CreateIndexStep`, `UpdateIndexStep`, `UpdateMappingIndexStep`, `ReindexStep`,
  `DeleteIndexIfExistsStep`, ... in `upgrade/steps/`) to the plan factory for the current minor
  jump: `upgrade/plan/factories/Upgrade<prev>to<current>PlanFactory.java`. If that factory doesn't
  exist yet, create it.
- Don't create a factory when there are no concrete steps. `UpgradePlanRegistry` generates no-op
  cross-minor and patch plans automatically (see its Javadoc).
- Each factory has a `*PlanFactoryIT` in `upgrade/src/it/java/.../plan/factories/`, which checks
  the resulting schema. Extend it for every step you add.
- Upgrade ITs pick the database from the `CAMUNDA_OPTIMIZE_DATABASE` environment variable
  (`elasticsearch` / `opensearch`), not from `-Ddatabase.type`.
- Keep the ES and OS index classes in sync (see `database-es-os.md`).

