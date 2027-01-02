---
paths:
- "optimize/backend/src/main/java/io/camunda/optimize/service/db/**"
- "optimize/util/optimize-commons/src/main/java/io/camunda/optimize/service/db/**"
---

# Optimize Elasticsearch / OpenSearch parity

Optimize supports Elasticsearch and OpenSearch with parallel implementations. Spring selects one at
startup with `@Conditional(ElasticSearchCondition.class)` or `@Conditional(OpenSearchCondition.class)`.

- Database-agnostic interfaces and base classes live in `service/db/{reader,writer,...}` and
  `service/db/schema/index/` (e.g. `AlertReader`, `TenantIndex`).
- Implementations live in `service/db/es/...` (`*ES`) and `service/db/os/...` (`*OS`), e.g.
  `AlertReaderES` / `AlertReaderOS`, `TenantIndexES` / `TenantIndexOS`.
- Any change to an `*ES` class needs the equivalent change in its `*OS` twin, and the reverse, in
  the same PR. If something has no equivalent on the other database, say so in the PR.
- New queries or mappings must be covered by integration tests that run against both databases
  (see `backend-testing.md`).
- Keep mapping changes additive. A change that is not additive, or one that bumps an index's
  `VERSION`, also needs an upgrade step (see `schema-and-upgrade.md`).

