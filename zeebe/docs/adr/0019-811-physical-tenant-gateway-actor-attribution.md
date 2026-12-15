# Attribute embedded gateway actor CPU to physical tenants

**Status**: Proposed (8.11)

**Purpose**: Defines how CPU used by the embedded gateway actor pool (#70807) is attributed to
physical tenants under [ADR 0016](0016-811-physical-tenant-actor-pool-and-cpu-accounting.md) when
`camunda.system.cpu-allocation.mode` is `fixed`, and documents the shared gateway work that remains
uncharged headroom.

## Context

When a broker runs with the embedded gateway enabled, the gateway side uses a dedicated
`ActorScheduler` (`gateway-zb-actors-N`) so gateway requests do not sit behind busy partition
actors (#70807). Before this decision, all gateway actors ran on that single shared scheduler in
the creating thread's `ThreadGroup`, outside every physical tenant's `ThreadGroup`. Because
`PhysicalTenantCpuAccounting` registers only each tenant's `ThreadGroup` with
`ThreadGroupCpuSampler`, gateway actor CPU was never charged to any tenant.

A Java thread's `ThreadGroup` is fixed when the thread is created, so one shared gateway thread
cannot belong to multiple tenant `ThreadGroup`s.

## Decision

For [#73587](https://github.com/camunda/camunda/issues/73587), when a broker runs with the
embedded gateway enabled and `camunda.system.cpu-allocation.mode=fixed`, give each physical tenant
that has an active local `ThreadGroup` on the broker its own dedicated gateway `ActorScheduler`
(1 CPU thread, 0 I/O threads), created lazily on demand.

- **ThreadGroup hierarchy**: each per-tenant gateway scheduler creates its threads
  (`gateway-<tenantId>-zb-actors-0`) in a child `ThreadGroup` (`gateway-<tenantId>`) whose parent
  is the tenant's existing `physical-tenant-<tenantId>` group from `PhysicalTenantActorSchedulers`.
  Because `ThreadGroupCpuSampler` charges every subgroup of a registered `ThreadGroup` to that
  registration, the tenant's existing `PhysicalTenantCpuAccounting` registration covers its
  gateway threads automatically. The child group is **not** registered separately (the sampler
  forbids nested registrations and each tenant keeps one budget).
- **Lifecycle**: a per-tenant gateway scheduler is only created when the tenant already has an
  active local `ThreadGroup` on this broker (i.e. local partitions and a CPU budget). When
  `PhysicalTenantActorSchedulers.release(tenantId)` releases the tenant's pool, a pool listener
  stops and removes the tenant's gateway scheduler as well.
- **Per-tenant gateway actors**: tenant-facing gateway actors lazily instantiate a per-tenant
  actor on the tenant's gateway scheduler when present:
  - `BrokerRequestManager` (in `BrokerClientImpl`, keyed by `request.getPartitionGroup()`)
  - gRPC and REST `ActivateJobsHandler` (via `TenantAwareActivateJobsHandler`; per-tenant
    `LongPollingActivateJobsHandler` subscribes only to its own tenant's `jobsAvailable` topic)
  - REST `LongPollingActivateProbesHandler`
  - gRPC `StreamJobsHandler` (including stream registration, `JobStreamConsumer` job push
    deserialization/delivery, and stream cleanup)
- **`cpu-allocation.mode: none` and standalone gateway**: `GatewayActorScheduler.tenantScheduler`
  always returns empty. No per-tenant gateway scheduler or actor is created, and no gateway actor
  is registered or charged.

## Remaining uncharged shared headroom

The following gateway-side work stays on the shared `GatewayActorScheduler` (`gateway-zb-actors-N`)
outside tenant `ThreadGroup`s and must be accounted for in broker headroom:

- **`BrokerTopologyManagerImpl`**: cluster-wide membership and topology gossip across all brokers
  and tenants (low, event-driven CPU).
- **`AtomixClientTransportAdapter`**: thin request/response transport adapter over Atomix
  `MessagingService` (actual I/O runs on Netty threads, already uncharged per ADR 0016 D7).
- **`JobStreamClientImpl` / `ClientStreamServiceImpl`**: cluster-wide job-stream transport manager
  with shared stream registry and server-connection state. Splitting it per tenant would add
  threads and duplicate connection/topology state; **job-stream push dispatch on this shared actor
  is the main residual uncharged gateway work** (whereas job deserialization and gRPC delivery on
  `StreamJobsHandler` are charged to the tenant).
- **Broker control-plane requests**: broker-initiated `BrokerClient` requests (checkpoints,
  rebalancing, partition scaling) that have no local tenant pool.
- **Cross-broker gateway requests**: requests arriving at this broker's embedded gateway for a
  physical tenant that has no local replicas (and therefore no local CPU budget or `ThreadGroup`)
  on this broker.
- **Standalone gateway processes**: standalone gateways have no broker CPU budget or local
  partition pools.

## Alternatives considered

- **Run per-tenant gateway actors on the tenant's existing `PhysicalTenantActorSchedulers` pool
  (Option 1B).** Adds zero threads, but reintroduces head-of-line blocking between a tenant's
  partition actors (e.g. a slow FEEL evaluation or paused `CpuBudgetGate`) and its own gateway
  request path, undermining #70807.
- **Keep a single shared gateway pool and charge CPU per request/tenant (Option 2).** Requires
  per-job `ThreadMXBean` CPU reads on the scheduler hot path and a second attribution path beside
  `ThreadGroupCpuSampler`, contradicting ADR 0016.
- **Split `ClientStreamServiceImpl` per tenant.** Duplicates cluster-wide stream management state
  and adds threads for comparatively small per-tenant work compared to `StreamJobsHandler`.

## Consequences

- With `cpu-allocation.mode=fixed` and an embedded gateway, each active physical tenant with
  local replicas on a broker adds one CPU actor thread (`gateway-<tenantId>-zb-actors-0`).
- Gateway actor CPU for tenant A is charged to `camunda.cpu.budget.used{physicalTenant="tenantA"}`
  and counts toward tenant A's debt and `CpuBudgetGate`, without affecting tenant B's budget.
- Gateway request handling for a tenant stays unblocked when the tenant's partition actors are
  busy or paused on CPU debt, so exhausted tenants receive timely `RESOURCE_EXHAUSTED` rejections
  from the command API.
