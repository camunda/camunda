# zeebe/atomix/cluster — agent notes

A hard fork of Atomix (history and copyright rules: [`../README.md`](../README.md)). It holds
Zeebe's Raft (`io.atomix.raft`), SWIM membership and messaging. These notes cover the Raft part.

## Raft is not the paper's Raft

Zeebe's Raft diverges from the Raft paper on purpose in some places and by accident in others.
Judge a Raft change against Zeebe's own protocol and its known deviations, which are in
[`docs/raft-review-guidelines.md`](docs/raft-review-guidelines.md). Read it before you write,
change or review code under `src/main/java/io/atomix/raft/`, and before you claim a Raft bug.

Vocabulary used across the code and the guidelines:

- **Poll**: Zeebe's pre-vote (`onPoll`, `handlePoll`).
- **Configure**: an RPC by which the leader sends its current configuration to a member before
  appending to it in a new term (`LeaderAppender#appendEntries`). Members adopt it directly
  (`RaftClusterContext#configure`).
- **Member types**: ACTIVE (voter), PROMOTABLE and PASSIVE (receive the log, do not vote),
  INACTIVE (not replicating).
- **Transfer**: coordinated leadership transfer, which catches the target up first
  (`rebalance/LeadershipTransferRunner`). **Hand-off**: `RaftServer#handOffLeadershipTo`, which
  sends TimeoutNow at once.
- **Incarnation**: stamped on every request and response. A response from another incarnation than
  the configuration expects counts as a failed request (`RaftContext#responseError`).
- **Fencing**: a configuration's fence list removes one incarnation of a member for good; that
  member turns INACTIVE (`RaftContext#onFenced`). System partition only.

## Proven, or hypothesis

A Raft safety or liveness claim is **proven** when a deterministic test drives the exact schedule
and fails: `ControllableRaftContexts` controls message delivery, timers, flush failures, restarts
and data loss per member. Without such a test, label the claim a **hypothesis** and name the
schedule that would prove it. Raft failure chains that read convincingly have turned out wrong
because one Zeebe-specific step (most often Configure) breaks them.

## Tests

- Scenario tests per feature: `src/test/java/io/atomix/raft/Raft*Test.java`.
- Random schedules: `RandomizedRaftTest` (safety properties), `RandomizedRaftJoinTest`,
  `RandomizedRaftScaleDownTest` and `RandomizedForceConfigureTest` (membership goals). The random
  operations leave reconfiguration out on purpose, see `RaftOperation`.

