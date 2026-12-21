# Allow bounded replica relocation when adding a tenant

**DRI**: Carlo Sana

**Status**: Accepted (8.11)

**Purpose**: Define when the share-aware planner may move existing replicas to admit a tenant.

**Audience**: Engineers maintaining Zeebe placement and cluster configuration.

## Context

A zone can have enough free CPU capacity in total but no broker with room for a new replica.
The share-aware planner can resolve some of these cases by moving existing replicas. This decision
applies to the planner, not to its adoption by the runtime coordinator.

## Decision

**D1. Preserve existing replicas by default.**
With an unchanged broker set, place new replicas first. Keep existing assignments if the resulting
layout fits.

**D2. Allow bounded repair as a last resort.**
If the candidate exceeds capacity, the planner may relocate existing replicas to relieve overloads.
This also applies when a tenant addition coincides with a share increase.

**D3. Do not rebalance for a tenant addition.**
An addition alone triggers neither optional balancing nor full redistribution.

**D4. Reject the addition if repair fails.**
If the planner cannot find a valid layout within its search budget, it returns a failure, not a
partial plan.

## Alternatives considered

- **Never move existing replicas.** The original policy requires manual intervention even when one
  relocation would suffice.
- **Automatically redistribute the zone.** A single addition could trigger copies across the entire
  zone.

## Consequences

- Operators may avoid a manual redistribution when capacity is fragmented.
- Applying a plan may incur extra disk and network I/O. The search budget limits planning work,
  not replica copies.
- This departs from the no-movement requirement in #71369. A failed search does not prove that no
  placement exists.

## Source

- [Weight-aware placement](https://github.com/camunda/pdp-initiative-pc-physical-tenants-at-scale/blob/main/noisy-neighbour/solutions/weight-aware-placement.md) (internal)
- [Original tenant-addition policy, #71369](https://github.com/camunda/camunda/issues/71369)

