---
paths:
- "optimize/util/optimize-commons/src/main/java/io/camunda/optimize/service/db/schema/**"
- "optimize/util/optimize-commons/src/main/java/io/camunda/optimize/service/db/es/schema/**"
- "optimize/util/optimize-commons/src/main/java/io/camunda/optimize/service/db/os/schema/**"
- "optimize/upgrade/**"
---

# Optimize index schema changes and upgrades

Every index class exposes `getVersion()`, and the version is part of the physical index name
(`OptimizeIndexNameService`).

- Avoid schema migrations. Keep schema changes additive (a new index, a new field) so that an
  upgrade needs no downtime. The schema manager applies additive changes when Optimize starts
  (`initializeSchema` creates missing indices and updates mappings and dynamic settings), so they
  need no upgrade step and no `VERSION` bump.
- A change that is not additive (changing or removing a field, bumping an index `VERSION`,
  deleting an index, reshaping existing data) only reaches existing installations through the
  upgrade module, `optimize/upgrade`. Check with the team before going that way. If it is needed,
  add the matching step (`CreateIndexStep`, `UpdateIndexStep`, `UpdateMappingIndexStep`,
  `ReindexStep`, `DeleteIndexIfExistsStep`, ... in `upgrade/steps/schema/`) to the plan factory for
  the current minor jump: `upgrade/plan/factories/Upgrade<prev>to<current>PlanFactory.java`. If
  that factory doesn't exist yet, create it.
- Don't create a factory when there are no concrete steps. `UpgradePlanRegistry` generates no-op
  cross-minor and patch plans automatically (see its Javadoc).
- Each factory has a `*PlanFactoryIT` in `upgrade/src/it/java/.../plan/factories/`, which checks
  the resulting schema. Extend it for every step you add.
- Upgrade ITs pick the database from the `CAMUNDA_OPTIMIZE_DATABASE` environment variable
  (`elasticsearch` / `opensearch`), not from `-Ddatabase.type`.
- Keep the ES and OS index classes in sync (see `database-es-os.md`).

