# Simulating share-aware replica placement

[simulation]: ../impl/src/test/java/io/camunda/zeebe/dynamic/config/impl/placement/PlacementSimulationMain.java
[workload]: ../impl/src/test/java/io/camunda/zeebe/dynamic/config/impl/placement/PlacementWorkload.java

How much state needs to move when a broker joins? In 50 synthetic trials with 50 tenants and
24 → 25 brokers, [incremental placement](share-aware-placement.md) needed **20 replica copies**
on average, compared with **718** for a full redistribution. Mean peak reserved utilization
rose by **2.28 percentage points**, from 86.45% to 88.73%.

The simulation counts each new replica once regardless of partition size. It does not measure
bytes transferred, elapsed migration time or actual CPU use. Both strategies use the same greedy
host selection rule. Starting from scratch gives a reference layout, not a proven optimum.

## Adding one tenant

The simulation places tenants one at a time, sets broker capacity to target 85% utilization
and adds one more tenant. With 50 existing tenants on 24 brokers, keeping all existing replicas
in place costs **1.44 percentage points** of peak utilization on average. Both strategies
succeeded in all 50 trials. With 10 tenants, the incremental strategy rejected 15 additions
and the full strategy rejected 11.

Each row covers 50 trials. The peak columns average successful trials only, so when either
strategy fails, the two means may describe different sets of workloads. Failures do not
distinguish fragmented free space from a shortage of total capacity.

|   Brokers × RF   | Existing tenants | Incremental peak | Full peak | Incremental failures | Full failures |
|------------------|-----------------:|-----------------:|----------:|---------------------:|--------------:|
| 9 × 3            |               10 |           89.14% |    88.36% |                   10 |             9 |
| 9 × 3            |               20 |           89.11% |    88.45% |                    5 |             5 |
| 9 × 3            |               50 |           86.59% |    86.40% |                    0 |             0 |
| 9 × 3            |              100 |           86.05% |    85.95% |                    0 |             0 |
| 24 × 3           |               10 |           93.89% |    90.25% |                   15 |            11 |
| 24 × 3           |               20 |           91.20% |    88.54% |                    4 |             3 |
| 24 × 3           |               50 |           87.95% |    86.51% |                    0 |             0 |
| 24 × 3           |              100 |           86.32% |    85.69% |                    0 |             0 |
| 16 × 2 and 8 × 1 |               10 |           92.71% |    89.83% |                   12 |             6 |
| 16 × 2 and 8 × 1 |               20 |           91.80% |    88.73% |                    4 |             2 |
| 16 × 2 and 8 × 1 |               50 |           88.09% |    86.99% |                    0 |             0 |
| 16 × 2 and 8 × 1 |              100 |           86.54% |    85.94% |                    0 |             0 |
| 15 × 2 and 9 × 1 |               10 |           92.18% |    89.51% |                   13 |             7 |
| 15 × 2 and 9 × 1 |               20 |           91.48% |    89.21% |                    9 |             4 |
| 15 × 2 and 9 × 1 |               50 |           87.97% |    87.00% |                    0 |             0 |
| 15 × 2 and 9 × 1 |              100 |           86.41% |    85.78% |                    0 |             0 |

## Broker changes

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

|       Brokers (RF)        | Incremental copies | Full copies | Incremental peak | Full peak |
|---------------------------|-------------------:|------------:|-----------------:|----------:|
| 9 → 10 (3)                |              37.26 |      562.36 |           82.14% |    81.04% |
| 24 → 25 (3)               |              19.86 |      717.68 |           88.73% |    86.45% |
| 24 → 27 (3)               |               3.00 |      723.18 |            3.04% |     2.68% |
| 24 → 23 (3)               |              33.64 |      725.10 |           84.62% |    83.53% |
| 16 → 17 (2) and 8 → 9 (1) |              32.92 |      710.78 |           86.64% |    84.73% |

## Reproduce the results

Run [PlacementSimulationMain][simulation] in your IDE with the `zeebe-cluster-config-impl` test
runtime classpath. The program does not start a cluster. The [workload generator][workload] adds
tenants sequentially with shares from `{1, 2, 4, 8}` and partition counts from `{1, 3, 6, 12}`.

|          Program arguments           |                                                                                          Output                                                                                           |
|--------------------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `--seed=42 --trials=50`              | Chart and table inputs above. Compare `incCpy` with `fullCpy` and `incPk%` with `fulPk%`. Check `incFl` and `fulFl` before comparing means: each strategy averages its successful trials. |
| `--leadership --seed=42 --trials=30` | Peak-to-mean estimated load on the same replicas for count, share and estimated-load scoring. A ratio of 1 means equal load. The planner assumes 30%; evaluation varies the overhead.     |
| `--profile --seed=42 --trials=30`    | Repeated plans on a fixed workload after warm-up. Reports elapsed time and thread allocations, not end-to-end broker latency.                                                             |

The default run also tests share increases. It only counts trials where the increase overloads
a broker. If `runs` is zero, the row contains no observations. The spread columns report
standard deviation, not the variance used by the planner's stopping rule.
