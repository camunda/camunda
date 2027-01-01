# zeebe/cluster-behavior

The cluster behavior: the capabilities that a binary supports, the capabilities that a cluster has
enabled, and how a broker tracks them. A capability is one behavior change of the engine, identified
by its ordinal in the `CapabilityCatalog`. The cluster behavior is the set of enabled capabilities
together with the behavior version.

## Modules

|   Module    |                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                           Purpose                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                            |
|-------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `api/`      | What every consumer uses: `CapabilityCatalog`, `ClusterBehavior` (package `io.camunda.zeebe.clusterbehavior`), the tracker interface `ClusterBehaviorTracker` and `EnabledBehaviorListener` (`...clusterbehavior.tracker`), and `ClusterMembers` (`...clusterbehavior.members`): the live members of the cluster with their type and supported capabilities, which the coordinator reads to decide when it can enable a new set.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                             |
| `encoding/` | `ClusterBehaviorValue` (`...clusterbehavior.encoding`): the serialized form of a `ClusterBehavior`. It is separate so that `api/` does not depend on msgpack.                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                                |
| `impl/`     | `LocalViewFile` (`...clusterbehavior.localview`): the file in which a broker keeps its local view of the enabled set, so that the view survives a restart. `LocalViewTracker` (same package): the broker's tracker. It reads the view from that file at startup and, on its own actor, takes each received set that is greater than the view, writes it to the file, and then calls the listeners. If the write fails, it tries again later. `LocalViewGossip` (`...clusterbehavior.gossip`): on its own actor, shares the broker's local view with the other members through the `ClusterGossiper`, and gives every view it receives to the tracker, so that a greater view reaches every broker. `MemberGossip` (same package): publishes what a member is, its type and the set that its binary supports, before the member joins the cluster. `GossipClusterMembers` (same package): the `ClusterMembers` of a running cluster, from the membership service and what each member published. `ClusterBehaviorGossipKeys` (same package) holds the keys of all these values, and `MemberTypeGossipCodec` encodes the type. |

Consumers, such as the engine, depend on `api/`. Whatever stores or sends a cluster behavior also
depends on `encoding/`. Every member, broker or not, depends on `impl/`, because it must call
`MemberGossip.publish` before it starts the cluster, so that the other members never see it without
its type and supported set. `AtomixClusterConfiguration` in `dist` does this for every process that
Spring starts: it publishes `BROKER` with the `broker` profile and `GATEWAY` without it. Brokers that
tests start without Spring, such as those of `EmbeddedBrokerRule` and `ClusteringRule`, publish
`BROKER` the same way through `TestClusterFactory.createClusterGossiper`. Only the broker creates
the tracker. It does so in `ClusterBehaviorTrackerStep`, with the file in the broker's data
directory next to the cluster topology file, and hands it to the engine of each partition through
`EngineDependencies`.

The test-jar of `api/` holds `InMemoryClusterMembers`, a `ClusterMembers` whose members a test sets.
Tests of the coordinator use it, through the `tests` classifier in Maven and
`projectArtifact(":zeebe-cluster-behavior-api", ArtifactKind.TESTS)` in Gradle.

A broker's tracker gives a reader the supported set and the broker's local view of the enabled set,
and calls a listener when the enabled set grows. The supported set comes from
`ClusterBehavior.supportedByThisBinary()`, which every place that needs the set of the binary uses.
Tracking issue:
[#68566](https://github.com/camunda/camunda/issues/68566).

## Ownership

Distributed Systems owns the whole folder, see `.codeowners`.
