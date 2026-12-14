# Architecture Decision Records

This directory contains ADRs for decisions that affect multiple modules across the monorepo.

## Tiers

|                            Scope                            |                    Location                     |
|-------------------------------------------------------------|-------------------------------------------------|
| Monorepo-wide (affects the whole repo or its core design)   | `docs/adr/` — this directory                    |
| Domain (spans a few related components, not the whole repo) | `docs/adr/<domain>/` — e.g. `docs/adr/storage/` |
| Module-scoped                                               | `<module>/docs/adr/`                            |

A **domain** is a logical subsystem that groups a few related components — for example, `storage`
(covers `db/`, `search/`, `webapps-schema/`, `schema-manager/`) or `security` (covers `security/`,
`authentication/`, `identity/`). A decision belongs at domain level when it is too broad for a
single module but does not affect the entire monorepo. Create the domain directory when the first
ADR for that domain is written.

## Index

- `security/001-endpoint-required-permission-mapping.md` — canonical v2 REST
  endpoint → required-permission mapping via the `x-required-permissions`
  OpenAPI vendor extension, with Spectral gap guard and engine drift guard
  (camunda/camunda#54727).
- `management/001-physical-tenant-health-status-topology.md` — health,
  readiness, and status semantics for multi-physical-tenant clusters;
  new `/cluster/v2/status` and `/cluster/v2/topology` endpoints
  (camunda/camunda#54299).
- `management/002-management-endpoint-authorization.md` — three-tier
  authorization model for management endpoints: unauthenticated actuators,
  per-tenant REST via the tenant's security chain, cluster-wide REST via
  the pre-configured cluster-admin (camunda/camunda#54898).
- `management/003-physical-tenant-management-endpoint-inventory.md` —
  authoritative inventory of management endpoints in 8.10: per-tenant and
  cluster-wide surfaces, actuator query-parameter selection, cluster-wide
  backup contract, backwards compatibility.
- `management/004-cluster-wide-history-backup.md` -
  Response contract of the cluster-wide history backup endpoints: per-tenant
  outcomes with no cluster-level aggregate, absence treated as success rather
  than failure, an all-or-nothing fan-out, and why the `backupHistory`
  actuator's backwards-compatible shape is not inherited
  (camunda/camunda#57738).
- `management/005-per-physical-tenant-schema-initialization.md` — per-tenant
  secondary-storage schema initialization: concurrent per-tenant init with
  background retry, a startup gate released once every tenant has settled and
  one is serviceable (held on gateway nodes for Elasticsearch/OpenSearch, on
  every node for RDBMS), a context abort only when every tenant fails
  terminally, and per-tenant state on `/actuator/health` outside every probe
  group (camunda/camunda#57025, camunda/camunda#54299, camunda/camunda#63674).
- `clients/0001-unify-spring-starter-on-multi-client-config-path.md` — collapse
  the `camunda-spring-boot-starter` onto a single (multi-client) auto-config
  path, remapping `camunda.client.*` to `camunda.clients.default.*`, with a
  `defaultCamundaClient` `@Primary` bean plus a `camundaClient` alias for
  backward compatibility (camunda/camunda#57344).
- `clients/0002-reserved-poll-capacity-for-job-worker.md` — a streaming job
  worker reserves `floor(0.25·maxJobsActive)` of its capacity for the poll path
  while pushed jobs starve the poll (polled jobs are refused); the lane limits
  only the push path, the single capacity count stays, poll-only workers are
  unchanged, no measurable throughput cost in a cluster A/B
  (camunda/camunda#59734).
- `storage/001-remove-numeric-key-from-identity-entity-filters.md` — drop the
  internal numeric `key` filter fields from `UserFilter`, `GroupFilter`,
  `TenantFilter`, and `MappingRuleFilter`; Identity entities are filtered by their
  business string IDs only, with `AuthorizationFilter.authorizationKey` and sort
  fields explicitly out of scope (camunda/camunda#41657).
- `storage/002-per-index-shard-configuration.md` — the global `number-of-shards`
  knob no longer applies to `index/` indices; the descriptor hierarchy is the
  single source of per-index shard defaults (the single-shard-by-design
  taxonomy), explicit config always wins, and `number-of-shards-per-index`
  becomes a typed POJO so it binds from environment variables
  (camunda/camunda#56246, camunda/camunda#56245, camunda/camunda#56117).
- `storage/003-storage-ordinal-lifecycle-tracking.md` — (Proposed) one document
  per storage ordinal in a per-tenant Prio1 index, created by the engine's
  "active ordinal" record, with a timestamp for every transition, written only
  by partition 1's exporter, applying transitions in log order so that a closed
  ordinal can be reopened, as scripted upserts from export handlers and
  conditional writes from the deletion job (a failed deletion returns to be
  retried with backoff); the engine's "ordinal retention elapsed" record, plus a
  minimum delay since the ordinal finished, makes it eligible, and a background
  job deletes an ordinal's indices only once no ordinal-controlled root entity
  is unfinished, sweeping template-recreated indices (camunda/camunda#56060).
- `security/002-tenant-access-provider-ownership-and-seam.md` — CSL `core` owns
  the concrete tenant-access provider and the `TenantOwnedEntity` contract; a
  uniform `TenantAccessProvider` seam across the read (search) and write
  (engine) paths, behavior-preserving, with the engine keeping its own
  anonymous/mt-off resolver rather than a decorator over the core provider
  (camunda-security-library#582).
- `secrets/001-central-secret-resolution-architecture.md` — the central secret
  resolution architecture: references established at authoring or write time,
  placeholders on the log with values injected only into the job hand-out, a
  memory-only lookup on the activation path with park-and-resolve on a miss,
  store-owned per-store caching bounded by TTL and size, one store per physical
  tenant configured under `camunda.secrets.*`, and per-reference
  `SECRET:REVEAL` on the gateway path only (camunda/camunda#56572).
- `secrets/002-secret-references-in-configuration.md` — `secret:<name>` references
  in properties marked to accept them, read from a configuration secrets store of
  their own that jobs can't reach, resolved in place on startup and refreshed per
  tenant on every node, with clients that build, check and switch to a new client,
  and literal credentials reported rather than rejected (camunda/camunda#69879).
- `probes/001-probe-primitive.md` — probes, a request from a client to a worker
  answered in the same HTTP request without a process instance or a job: routing
  on an opaque `probeId`, REST long polling that mirrors job activation with one
  poll for up to 100 probe IDs, an absolute deadline set by the gateway, secrets
  detected at `CREATE` and injected at collection, `ANSWERED` never carrying
  `data`, and the `PROBE` resource type with `CREATE` and `ANSWER`; the full
  specification (decisions and acceptance tests) is in `probes/probes-specification.md`
  (camunda/camunda#68861, camunda/product-hub#3433).
- `orchestration-cluster/` — decisions spanning the broker, gateways, and
  auth/authz layer: JVM/JRE image strategy, physical-tenant request scoping,
  provider selection, authorization routing, gRPC authentication, configuration
  resolution, exporter assignment, and async context propagation. See
  [`orchestration-cluster/README.md`](orchestration-cluster/README.md).
- `gradle/001-gradle-experimental-ci-integration.md` — how the experimental
  Gradle build stays aligned with Maven as the source of truth, with focused
  Gradle checks on relevant changes, a complete CI path selectable by build tool,
  scheduled Gradle tests (full CI).

