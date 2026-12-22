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
succeeded in all 50 trials. With 10 tenants, the incremental strategy rejected 12 additions
and the full strategy rejected 11.

At three brokers and RF 3, every partition must be on every broker, so both strategies
produce identical results when adding a tenant.

Each row covers 50 trials. The peak columns average successful trials only, so when either
strategy fails, the two means may describe different sets of workloads. Failures do not
distinguish fragmented free space from a shortage of total capacity.

|   Brokers × RF   | Existing tenants | Incremental peak | Full peak | Incremental failures | Full failures |
|------------------|-----------------:|-----------------:|----------:|---------------------:|--------------:|
| 3 × 3            |               10 |           89.28% |    89.28% |                   13 |            13 |
| 3 × 3            |               20 |           88.79% |    88.79% |                    2 |             2 |
| 3 × 3            |               50 |           86.37% |    86.37% |                    0 |             0 |
| 3 × 3            |              100 |           85.80% |    85.80% |                    0 |             0 |
| 6 × 3            |               10 |           90.56% |    89.90% |                   12 |            12 |
| 6 × 3            |               20 |           88.02% |    87.75% |                    5 |             5 |
| 6 × 3            |               50 |           87.07% |    86.97% |                    0 |             0 |
| 6 × 3            |              100 |           85.96% |    85.91% |                    0 |             0 |
| 9 × 3            |               10 |           89.33% |    88.36% |                    9 |             9 |
| 9 × 3            |               20 |           89.11% |    88.45% |                    5 |             5 |
| 9 × 3            |               50 |           86.59% |    86.40% |                    0 |             0 |
| 9 × 3            |              100 |           86.05% |    85.95% |                    0 |             0 |
| 24 × 3           |               10 |           94.02% |    90.25% |                   12 |            11 |
| 24 × 3           |               20 |           91.34% |    88.54% |                    3 |             3 |
| 24 × 3           |               50 |           87.95% |    86.51% |                    0 |             0 |
| 24 × 3           |              100 |           86.32% |    85.69% |                    0 |             0 |
| 4 × 2 + 2 × 1    |               10 |           90.32% |    90.13% |                   14 |            14 |
| 4 × 2 + 2 × 1    |               20 |           89.47% |    89.07% |                    4 |             4 |
| 4 × 2 + 2 × 1    |               50 |           86.75% |    86.59% |                    0 |             0 |
| 4 × 2 + 2 × 1    |              100 |           86.04% |    85.98% |                    0 |             0 |
| 4×2 + 4×2 + 2×1  |               10 |           89.76% |    89.30% |                    8 |             8 |
| 4×2 + 4×2 + 2×1  |               20 |           89.16% |    88.78% |                    2 |             2 |
| 4×2 + 4×2 + 2×1  |               50 |           87.33% |    87.24% |                    0 |             0 |
| 4×2 + 4×2 + 2×1  |              100 |           86.11% |    86.03% |                    0 |             0 |
| 16 × 2 and 8 × 1 |               10 |           93.33% |    89.83% |                    7 |             6 |
| 16 × 2 and 8 × 1 |               20 |           92.11% |    88.73% |                    2 |             2 |
| 16 × 2 and 8 × 1 |               50 |           88.09% |    86.99% |                    0 |             0 |
| 16 × 2 and 8 × 1 |              100 |           86.54% |    85.94% |                    0 |             0 |
| 15 × 2 and 9 × 1 |               10 |           93.11% |    89.51% |                    8 |             7 |
| 15 × 2 and 9 × 1 |               20 |           92.33% |    89.21% |                    4 |             4 |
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
3% for adding three, and 80% for removal. For multi-zone clusters, copies are summed across zones
and the peak is the highest broker utilization across all zones. The simulation skips removal
when it would leave fewer brokers than replicas, as with three brokers at RF 3.

|       Brokers (RF)        | Incremental copies | Full copies | Incremental peak | Full peak |
|---------------------------|-------------------:|------------:|-----------------:|----------:|
| 3 → 4 (3)                 |             117.96 |      207.74 |           68.35% |    67.51% |
| 6 → 7 (3)                 |              55.78 |      470.84 |           78.12% |    77.15% |
| 9 → 10 (3)                |              37.26 |      562.36 |           82.14% |    81.04% |
| 24 → 25 (3)               |              19.86 |      717.68 |           88.73% |    86.45% |
| 24 → 27 (3)               |               3.00 |      723.18 |            3.04% |     2.68% |
| 24 → 23 (3)               |              33.64 |      725.10 |           84.62% |    83.53% |
| 4 → 5 (2) and 2 → 3 (1)   |              94.06 |      512.72 |           72.96% |    72.02% |
| 2× 4 → 5 (2) + 2 → 3 (1)  |             143.00 |      837.08 |           72.99% |    72.01% |
| 16 → 17 (2) and 8 → 9 (1) |              32.92 |      710.78 |           86.64% |    84.73% |

## Why stop before matching full redistribution?

The [stopping tolerances](share-aware-placement.md#when-to-stop-moving-replicas) aim for the
knee of the curve: the point where moving more replicas buys little improvement in balance.
Peak utilization limits how busy the busiest broker can be relative to the reference layout.
Variance also accounts for underused brokers that the peak alone can hide.

### Sweeping the stopping tolerances

Run `PlacementSimulationMain --sweep --seed=42 --trials=50` to compare 54 settings on the
same 50 workloads. Each trial adds one broker to each of three zones (4, 4 and 2 brokers,
RF 2, 2 and 1) with 50 tenants and a 90% initial utilization target.

Each curve fixes the relative peak tolerance and varies only the absolute variance tolerance.
The absolute peak allowance stays at 2 percentage points and the relative variance allowance
at 50%. The larger allowance for each metric applies, so 0% still allows 2 points of peak slack.

```mermaid
xychart-beta
    x-axis "Absolute variance tolerance (pp²)" [0, 1, 2, 3, 4, 5, 6, 7, 8]
    y-axis "Mean replica copies" 135 --> 155
    line [153.36, 144.84, 143.00, 141.72, 140.62, 139.76, 139.18, 138.60, 138.14]
    line [153.36, 144.84, 143.00, 141.72, 140.62, 139.72, 139.06, 138.36, 137.86]
    line [153.36, 144.84, 143.00, 141.72, 140.62, 139.62, 138.84, 137.92, 137.24]
    line [153.36, 144.84, 143.00, 141.72, 140.62, 139.62, 138.84, 137.86, 137.14]
```

At the right edge, the curves from top to bottom are 0%, 3%, 4% and 5% relative peak
allowance. The 6% and 8% curves coincide with 5% at every plotted point.

**Variance drives movement near the defaults.** All six curves coincide through 4 pp².
The first step from 0 to 1 pp² saves 8.52 copies on average. The next step to the default
2 pp² saves another 1.84. There is no distinct knee at the default.

At the default 5% peak allowance, relaxing variance from 2 to 8 pp² reduces mean copies
from 143.00 to 137.14. Mean peak utilization rises from 72.99% to 73.76%, and the mean
standard deviation of utilization rises from 1.20 to 2.58 percentage points.

### Does the peak guard change placement?

**Keep both criteria.** Removing the peak guard changes only 71 of 2,000 placements,
but 60 of those changes occur on 50- or 100-broker clusters. In the largest paired
regression (100 → 101 brokers, RF 3, 10 tenants, zero-based trial 6), variance alone
leaves a broker at 100% utilization. With both criteria the peak is 66.67%, at a cost
of three copies instead of one. The overall maximum hides this difference.

Run `PlacementSimulationMain --ablation --seed=42 --trials=50` for one CSV row per plan.
Each policy starts from the same placement and adds one broker per zone. The eight original
topologies plus 50 and 100 brokers at RF 3 each contribute 50 trials per tenant count.
Capacity and coverage remain mandatory. No plan failed, exhausted its budget or fell back.

|   Criteria    | Changed vs both | Mean copies | p95 copies | Mean peak | p95 peak | Max peak | Mean spread (pp) |
|---------------|----------------:|------------:|-----------:|----------:|---------:|---------:|-----------------:|
| Both          |               0 |       54.47 |        201 |    81.26% |   92.06% |     100% |             2.05 |
| Variance only |              71 |       54.34 |        201 |    81.57% |   92.86% |     100% |             2.08 |
| Peak only     |           1,791 |       41.84 |        173 |    82.71% |   92.96% |     100% |             6.87 |
| Coverage only |           1,983 |        1.50 |          3 |    92.24% |     100% |     100% |            25.68 |

Changed means at least one partition has a different set of replica hosts. Percentiles use
nearest rank across trials. Spread is the largest within-zone utilization standard deviation
in each trial, averaged across trials.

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
