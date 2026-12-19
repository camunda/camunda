# Share-aware partition placement

**Experiment, not a cluster setting.** The coordinator does not use the share-aware planner or
weighted leader assignment. The existing additive reassigners share the [replica selector][selector]
with the experiment but still order brokers by replica count, then leader count. Round robin is unchanged.

When a broker joins, how much state needs to move? In a simulation with 50 tenants and 24 → 25
brokers, keeping existing assignments cut the mean number of replica copies from **718 to 20**.
The busiest broker reserved **88.73%** of usable CPU instead of **86.45%**. These are simulated
reservations, not measured CPU usage. A copy counts once regardless of the size of the partition.

## What the planner decides

The [planner] takes the current assignments and the desired brokers, partitions, tenant shares,
replication factor (RF) and usable capacity. It returns a target layout, not a sequence of cluster
operations. Run it once per zone with that zone's RF. For example, RF 2 in east and RF 1 in west
means two distinct brokers in east and one in west for **each** partition. Idle capacity in west
cannot compensate for a missing replica in east.

Each replica reserves its tenant's share, even when it is a follower. A broker's reserved load is
the sum of these shares. All brokers in a zone have the same usable capacity in this model.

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
    B -->|Tenant addition cannot fit| I
```

The same greedy rule fills missing replicas and builds a full placement from an empty layout:
choose the least-loaded brokers that do not already host the partition. The difference is which
replicas the planner keeps before it starts.

| Change | What can move? |
| --- | --- |
| Add a tenant | Only new replicas. Reject an addition that needs other replicas to move. |
| Remove a tenant or decrease its share | Leave other replicas in place if the remaining layout fits. |
| Increase a share | If it fits, move nothing. Otherwise try the affected tenants first. If stuck, discard that attempt and retry from the original layout with all tenants eligible, subject to the remaining search budget. |
| Add or remove brokers | Rehome displaced replicas, repair overloads, then improve balance. Use as many brokers as there are replicas or brokers, whichever is smaller. |

### Example: why retry from the original layout?

Tenant A doubles its share from 4 to 8. Each broker has capacity 10 and RF is 1. A1 and A2
are different partitions of A. B, C and D have one partition each, with shares 4, 3 and 1.

| Step | Broker 0 | Broker 1 | Broker 2 |
| --- | --- | --- | --- |
| Before | A1 + B = 8 | A2 + C = 7 | D = 1 |
| New shares | A1 + B = **12** | A2 + C = **11** | D = 1 |
| Move A1 only | B = 4 | A2 + C = **11** | A1 + D = 9 |
| Restart and move B and C | A1 = 8 | A2 = 8 | B + C + D = 8 |

After moving A1, neither destination can take A2. Restarting avoids an unnecessary copy of A1.
The planner evaluates both attempts in memory. Only the final layout counts toward replica copies.
See the [placement tests][tests] for this case and other examples.

## When to stop moving replicas

Repair is mandatory. Better balance is optional. For a broker change the planner compares the
current candidate with a greedy layout built from scratch. This reference is **not a proven optimum**.
It may exceed capacity for scoring purposes, but a returned target must fit.

The planner scores a move of share `w` from load `A` to load `B` by `w × (A − B − w)`.
This is half the reduction in the sum of squared loads. It rewards progress even when several
brokers tie for the peak. For example, moving 20 units from `[80, 80, 80, 0]` to obtain
`[60, 80, 80, 20]` improves balance without changing the peak.

After covering the brokers, stop when **both** metrics are within tolerance. For a reference
value `r`, the upper limit is `r + max(absolute tolerance, relative tolerance × r)`.

| Metric | Absolute tolerance | Relative tolerance |
| --- | ---: | ---: |
| Peak utilization | 2 percentage points | 5% |
| Variance of utilization | 2 squared percentage points | 50% |

For example, reference variance 3 permits variance 5. The simulation prints **standard deviation**,
not variance. Coverage is checked separately: adding a 25th broker to 24 equally loaded brokers
can already satisfy the peak tolerance while leaving the new broker empty.

Repair and balancing share a limit of 500,000 candidate evaluations per zone. This counts examined
partitions, not replica copies or elapsed time. If the search stops early, keep a feasible, covered
layout even if it misses the balance goal. On broker changes, try a full placement if repair or
coverage failed. A failed heuristic search does not prove that no valid layout exists.

## Preferred leaders do not change reservations

After merging the zone layouts, [priority assignment][leaders] scores preferred leaders on fixed
replica sets. It estimates load as `reserved load + 0.30 × sum of preferred leaders' shares`.
The 30% is a modeling assumption, not a measured constant or additional CPU reservation.

The highest-priority eligible zones supply the preferred leaders. The planner keeps eligible
primaries initially, assigns missing ones and makes one pass over the partitions to improve the
estimated load. Changing the preferred leader changes election priorities, not replica locations.
Actual Raft leadership can differ from these preferences.

## Simulation results

The chart shows mean replica copies when scaling from 24 to 25 brokers at about 90% initial
utilization, RF 3. Bars show full placement; the line shows incremental placement.

```mermaid
xychart-beta
    x-axis "Physical tenants" [10, 20, 50, 100]
    y-axis "Mean replica copies" 0 --> 1500
    bar [155.50, 282.88, 717.68, 1402.42]
    line [14.04, 16.80, 19.86, 29.44]
```

For **50 tenants**, the following means compare copies and peak reserved utilization across
50 trials per scenario. Initial utilization targets are 90% for adding one broker per zone,
3% for adding three, and 80% for removal. In the two-zone case, copies are summed across zones
and the peak is the highest broker utilization across both zones.

| Brokers (RF) | Incremental copies | Full copies | Incremental peak | Full peak |
| --- | ---: | ---: | ---: | ---: |
| 9 → 10 (3) | 37.26 | 562.36 | 82.14% | 81.04% |
| 24 → 25 (3) | 19.86 | 717.68 | 88.73% | 86.45% |
| 24 → 27 (3) | 3.00 | 723.18 | 3.04% | 2.68% |
| 24 → 23 (3) | 33.64 | 725.10 | 84.62% | 83.53% |
| 16 → 17 (2) and 8 → 9 (1) | 32.92 | 710.78 | 86.64% | 84.73% |

### Reproduce the results

Run [PlacementSimulationMain][simulation] in your IDE with the `zeebe-cluster-config-impl` test
runtime classpath. The program does not start a cluster. The [workload generator][workload] adds
tenants sequentially with shares from `{1, 2, 4, 8}` and partition counts from `{1, 3, 6, 12}`.

| Program arguments | Output |
| --- | --- |
| `--seed=42 --trials=50` | Chart and table inputs above. Compare `incCpy` with `fullCpy` and `incPk%` with `fulPk%`. Check `incFl` and `fulFl` before comparing means: each strategy averages its successful trials. |
| `--leadership --seed=42 --trials=30` | Peak-to-mean estimated load on the same replicas for count, share and estimated-load scoring. A ratio of 1 means equal load. The planner assumes 30%; evaluation varies the overhead. |
| `--profile --seed=42 --trials=30` | Repeated plans on a fixed workload after warm-up. Reports elapsed time and thread allocations, not end-to-end broker latency. |

[planner]: ../impl/src/main/java/io/camunda/zeebe/dynamic/config/impl/placement/IncrementalPlacementStrategy.java
[selector]: ../impl/src/main/java/io/camunda/zeebe/dynamic/config/impl/placement/GreedyReplicaSelector.java
[leaders]: ../impl/src/main/java/io/camunda/zeebe/dynamic/config/impl/placement/PreferredLeaderAssignment.java
[tests]: ../impl/src/test/java/io/camunda/zeebe/dynamic/config/impl/placement/PlacementStrategyTest.java
[simulation]: ../impl/src/test/java/io/camunda/zeebe/dynamic/config/impl/placement/PlacementSimulationMain.java
[workload]: ../impl/src/test/java/io/camunda/zeebe/dynamic/config/impl/placement/PlacementWorkload.java
