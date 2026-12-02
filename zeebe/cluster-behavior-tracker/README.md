# zeebe/cluster-behavior-tracker

The capabilities that a broker supports, and the broker's local view of the capabilities that are
enabled in the cluster. Each broker has one tracker. A reader can get both sets at any time, and can
add a listener that is called when the enabled set grows. The sets are `ClusterBehavior` values from
`zeebe/cluster-behavior/api`. Tracking issue: [#68566](https://github.com/camunda/camunda/issues/68566).

## Modules

| Module  |                                                                        Purpose                                                                        |
|---------|-------------------------------------------------------------------------------------------------------------------------------------------------------|
| `api/`  | `ClusterBehaviorTracker` and `EnabledBehaviorListener`. Depends only on `zeebe-cluster-behavior`.                                                     |
| `impl/` | `StubClusterBehaviorTracker`: a temporary tracker that returns the supported set it is given and an empty enabled set, and never calls its listeners. |

Consumers, such as the engine, depend on `api/`. Only the broker, which creates the tracker,
depends on `impl/`. The broker creates it in `ClusterBehaviorTrackerStep` and hands it to the
engine of each partition through `EngineDependencies`.
