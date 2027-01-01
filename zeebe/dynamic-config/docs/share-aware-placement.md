# Share-aware replica placement

[planner]: ../impl/src/main/java/io/camunda/zeebe/dynamic/config/impl/placement/IncrementalPlacementStrategy.java
[selector]: ../impl/src/main/java/io/camunda/zeebe/dynamic/config/impl/placement/GreedyReplicaSelector.java
[leaders]: ../impl/src/main/java/io/camunda/zeebe/dynamic/config/impl/placement/PreferredLeaderAssignment.java
[tests]: ../impl/src/test/java/io/camunda/zeebe/dynamic/config/impl/placement/PlacementStrategyTest.java

The [planner] answers one question: which brokers should host each partition's replicas after
a topology change? It returns a target layout for one zone. It does not schedule copies or apply
changes to the cluster.

The coordinator does not call the share-aware planner yet. The existing additive reassigners
use the same [replica selector][selector], but still rank brokers by replica count, then leader
count. Round robin is unchanged.

## Terms

- **Retained layout**: replicas from the current placement that stay on brokers in the desired zone,
  trimmed to the desired replication factor.
- **Missing replica**: a partition slot that still needs a host after retaining existing replicas.
- **Repair move**: relocates one replica from an over-capacity host to a destination that can absorb
  its share. Repair is mandatory.
- **Balance move**: relocates one replica to improve load balance after capacity is satisfied. Balance
  is optional.
- **Greedy reference**: a layout built from scratch used to set the balance targets. It may exceed
  capacity for scoring purposes but is never returned as a target.
- **Coverage**: the number of non-empty brokers reached by a layout, compared with the number of
  replicas or brokers, whichever is smaller.
- **Candidate evaluation**: one partition examined while looking for a repair or balance move. The
  search has a fixed budget of these evaluations per zone.

## How the planner chooses brokers

Each replica reserves its tenant's CPU share, including followers that might become leaders.
For example, a broker with two replicas of share 4 and one of share 1 reserves 9 units. If its
usable capacity is 10, its utilization is 90%. This is a reservation, not measured CPU usage.

All brokers in a zone have the same usable capacity in this model. The replication factor (RF)
applies separately in each zone. With RF 2 in east and RF 1 in west, every partition needs two
distinct brokers in east and one in west. Spare capacity in west cannot fill a slot in east.

The planner processes partitions with missing replicas in descending order of share. For each
partition, it chooses the least-loaded brokers that do not already host it. Both entry points
use this rule:

- `planFromScratch` starts with empty brokers. It can change every assignment.
- `plan` starts with the replicas that still belong on surviving brokers. What can move next
  depends on the change.

|                Change                 |                                                                                              What can move?                                                                                              |
|---------------------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Add a tenant                          | Place new replicas first. Move existing replicas only to repair overloads if the new replicas do not fit.                                                                                                |
| Remove a tenant or decrease its share | Leave other replicas in place if the remaining layout fits.                                                                                                                                              |
| Increase a share                      | If it fits, move nothing. Otherwise try the affected tenants first. If stuck, discard that attempt and retry from the original layout with all tenants eligible, subject to the remaining search budget. |
| Add or remove brokers                 | Rehome displaced replicas, repair overloads, then improve balance. Use as many brokers as there are replicas or brokers, whichever is smaller.                                                           |

```mermaid
flowchart TD
    A[Keep replicas on surviving brokers] --> B[Place missing replicas, largest share first]
    B --> C{Over capacity?}
    C -->|Yes| D[Repair overloads]
    D -->|Repaired| E{Broker set changed?}
    C -->|No| E
    E -->|Yes| F[Improve balance and check coverage]
    E -->|No| G[Validate target]
    F -->|Covered| G
    F -->|Missing coverage| H[Try a full placement]
    D -->|Stuck after broker change| H
    H -->|Fits| G
    H -->|No plan| I[Report failure]
    D -->|Stuck without broker change| I
```

### Example: making room for a new tenant

Two brokers each reserve 4 of 10 units. A new tenant needs one replica of share 7. Neither broker
has room, but moving one existing replica gives loads of 8 and 7. The planner considers the
intermediate overload only in memory. If the new replica had share 6, it would fit without a move.

The [bounded repair policy](adr/0003-811-bounded-repair-on-tenant-addition.md) differs from the
[original no-movement policy](https://github.com/camunda/camunda/issues/71369).
With unchanged brokers, an addition can trigger bounded repair, even alongside a share increase,
but never optional balancing or full redistribution. If repair fails, the planner rejects the
addition. The search budget limits candidate evaluations, not the number of copies.

### Example: why retry from the original layout?

Tenant A doubles its share from 4 to 8. Each broker has capacity 10 and RF is 1. A1 and A2
are different partitions of A. B, C and D have one partition each, with shares 4, 3 and 1.

|           Step           |    Broker 0     |    Broker 1     |   Broker 2    |
|--------------------------|-----------------|-----------------|---------------|
| Before                   | A1 + B = 8      | A2 + C = 7      | D = 1         |
| New shares               | A1 + B = **12** | A2 + C = **11** | D = 1         |
| Move A1 only             | B = 4           | A2 + C = **11** | A1 + D = 9    |
| Restart and move B and C | A1 = 8          | A2 = 8          | B + C + D = 8 |

After moving A1, neither destination can take A2. Restarting avoids an unnecessary copy of A1.
The planner evaluates both attempts in memory. Only the final layout counts toward replica copies.
See the [placement tests][tests] for this case and other examples.

## When to stop moving replicas

Repair is mandatory. Better balance is optional. For a broker change the planner compares the
current candidate with a greedy layout built from scratch. This reference is **not a proven optimum**.
It may exceed capacity for scoring purposes, but a returned target must fit.

### Balance gain and variance

The planner scores a move of share `w` from load `A` to load `B` by `w × (A − B − w)`.
This is not a first-order approximation: it is exactly half the reduction in the sum of squared
loads.

Moving `w` changes only the source and destination loads:

```text
old squared loads:  A² + B²
new squared loads:  (A − w)² + (B + w)² = A² − 2Aw + w² + B² + 2Bw + w²
new - old = -2Aw + 2w² + 2Bw = 2w(B + w - A) = -2w(A - B - w)
```

Variance is related to the sum of squared loads by

```text
variance = (1 / n) × (Σ load_i² − n × mean²)
```

A move does not change the total load, so the mean is constant. Therefore the change in variance
is `new − old = −2 × gain / n`, or equivalently a positive gain reduces variance by `2 × gain / n`.
Maximizing the gain maximizes the reduction in load variance. Because all brokers in a zone share
the same capacity, this is also the change in utilization variance in percentage points.

The planner reports `old − new` (a reduction), not `new − old` (a delta), because the search
maximizes a benefit: a positive gain means the move improves balance, and a non-positive gain is
skipped. Using `new − old` would make improving moves negative and require inverting every
comparison.

The gain rewards progress even when several brokers tie for the peak. For example, moving 20
units from `[80, 80, 80, 0]` to obtain `[60, 80, 80, 20]` improves balance without changing the
peak. The search picks the best positive-gain move at each step, so it improves variance
monotonically while it runs but does not prove a global variance minimum.

After covering the brokers, stop when **both** metrics are within tolerance. For a reference
value `r`, the upper limit is `r + max(absolute tolerance, relative tolerance × r)`.

|         Metric          |          Absolute tolerance | Relative tolerance |
|-------------------------|----------------------------:|-------------------:|
| Peak utilization        |         2 percentage points |                 5% |
| Variance of utilization | 2 squared percentage points |                50% |

For example, reference variance 3 permits variance 5. Coverage is checked separately: adding a
25th broker to 24 equally loaded brokers can already satisfy the peak tolerance while
leaving the new broker empty.

Repair and balancing share a limit of 500,000 candidate evaluations per zone. This counts examined
partitions, not replica copies or elapsed time. If the search stops early, keep a feasible, covered
layout even if it misses the balance goal. On broker changes, try a full placement if repair or
coverage failed. A failed heuristic search does not prove that no valid layout exists.

## Choosing preferred leaders

Two brokers can lead the same number of partitions but serve tenants with very different CPU
shares. Once the zone layouts are combined, [preferred leader assignment][leaders] ranks the
existing replicas without moving any of them. The coordinator does not use these priorities yet.

The score for a broker is its reserved load plus 30% of the shares of the partitions it is
preferred to lead. For example, a broker that reserves 9 units and leads a partition of share 4
scores 10.2. Its reservation stays at 9. The 30% overhead is an assumption, not a measurement.

Only replicas in the highest-priority eligible zones can be preferred leaders. The algorithm
keeps eligible previous choices, fills gaps and then makes one pass to improve the scores.
Election priorities express a preference; Raft can elect a different leader.

See the [placement simulation](share-aware-placement-simulation.md) for the trade-off between
replica copies and peak reserved CPU, and for instructions on comparing leader scores.
