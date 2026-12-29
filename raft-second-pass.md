# Zeebe Raft, second pass: Ongaro's thesis and etcd raft

Code under test: `main` @ `4078143951e`, `zeebe/atomix/cluster/src/main/java/io/atomix/raft/`
(paths below are relative to it). References:

- Ongaro, *Consensus: Bridging Theory and Practice* (PhD thesis, 2014): chapters 3, 4, 5, 6,
  9.6 and 10, plus Ongaro's later correction for single-server membership changes.
- etcd raft (`github.com/etcd-io/raft`, HEAD `2acdff9d`, 2026-12-11), used as the battle-tested
  reference implementation of the same feature set (pre-vote, check-quorum, learners, joint
  consensus, leadership transfer).

The first pass (Raft paper) found D1–D11; they are not repeated here. Every finding marked
**proven** is demonstrated by a test that asserts the thesis or etcd behaviour and fails on the
current code (`zeebe/atomix/cluster/src/test/java/io/atomix/raft/RaftThesisConformanceTest.java`).

## Summary

| # | Rule | What Zeebe does | Consequence | Status |
|---|---|---|---|---|
| E1 | Thesis §4.1: a configuration takes effect when it is in the server's log, and is dropped with its entry. etcd: config changes only by applying committed entries | Followers adopt the leader's latest, possibly uncommitted, config from the Configure RPC, keep it when the entry never arrives, and later store it as committed | A membership change the cluster abandoned is committed on a follower and **enacted** when it leads | **Proven**, membership safety |
| E2 | Thesis §9.6 / etcd: a pre-vote never changes the receiver's term | A poll, even a rejected one, raises the receiver's term and clears its leader | A node that cannot win deposes a healthy leader; pre-vote's purpose is defeated | **Proven**, liveness |
| E3 | etcd `findConflictByTerm` (thesis §3.5 calls this optional) | One round trip per divergent entry | Slow rejoin of a follower with a long divergent tail | **Proven**, liveness (thesis-optional) |
| E4 | Thesis §3.10: catch the target up and stop accepting requests before TimeoutNow | `handOffLeadershipTo` sends TimeoutNow at once | Extra election and seconds without a leader, target does not win | **Proven**, availability (rare path) |
| E5 | Thesis §5.1: the snapshot carries the configuration as of its index | `InstallRequest` has none; after install the follower reloads its own stored config | Briefly an older membership view after install | By reading, not proven |
| E6 | Thesis §6.2: step down after one election timeout without a majority | 2× election timeout, and only evaluated on send failures | Deposed leader keeps accepting writes it cannot commit for longer | By reading, harmless for safety (no Raft reads) |

Both independent reviews (thesis and etcd) arrived at E1 first.

## E1 — Followers take the configuration from the Configure RPC, not from their log (proven)

**Rule.** Thesis §4.1: "The new configuration takes effect on each server as soon as it is added
to that server's log … each server always uses the latest configuration found in its log … a log
entry for a configuration change can be removed … a server must be prepared to fall back to the
previous configuration in its log." etcd changes a node's configuration only when it applies a
committed entry or restores a snapshot's `ConfState`.

**Implementation.**
- The leader sends a Configure RPC with its current configuration before any append when the
  member's configuration index is behind (`roles/LeaderAppender.java:1007-1014`).
- The follower adopts it without checking that its log has that entry
  (`roles/InactiveRole.java:96-125` → `cluster/impl/RaftClusterContext.java:775-805`).
- Falling back happens only when the log is truncated at or below the configuration's index
  (`roles/PassiveRole.java:125-133`). If the entry never arrived, nothing is truncated, and the
  configuration stays.
- A later leader's Configure with an older or equal index is ignored, because `configure` only
  compares indexes, not terms (`RaftClusterContext.java:782-784`), yet answered OK. The leader
  takes the follower's reported index and never resends (`LeaderAppender.java:274-277`).
- When the follower's commit index passes that index, the abandoned configuration is stored as
  committed (`impl/RaftContext.java:826-831` → `RaftClusterContext.java:946-977`).
- If that follower later leads while holding a joint configuration, it completes the change
  (`roles/LeaderRole.java:142-164`).

**Proof.** Test `followerDoesNotCommitAConfigurationThatIsNotInItsLog` (3 members):
1. A leads term 1 and appends a joint configuration J at index 3 that demotes C to PASSIVE.
2. Only the Configure RPC of J reaches B; no member receives the entry. A crashes and loses the
   unflushed entry.
3. C is elected in term 2 under the old configuration, and its initial entry takes index 3.

```
config-from-rpc: J index=3, B adopted J=true; leader=[2]/t2 config index=0;
B commit=3 log last=3 config index=3 stored index=3
```

B's log entry 3 is C's term-2 entry, yet B has stored J (index 3, term 1) as its committed
configuration. Then B restarts and becomes leader:

```
config-from-rpc after B leads: roles=[FOLLOWER/t3, LEADER/t3, PASSIVE/t3];
C's type in configs of A,B,C=PASSIVE,PASSIVE,PASSIVE; configs: Configuration[index=5, term=3, ...]
```

C is demoted on every member, by a change that was never committed and that the leader of term 2
did not have.

**Why it matters.**
- The invariant "a committed configuration is in every later leader's log" is broken, and the
  divergence survives restarts.
- A reconfiguration that failed or timed out for its requester can take effect later, at an
  arbitrary moment, which the dynamic-config layer above does not expect.
- Joint consensus is safe because a majority of C_old holds C_old,new in its logs before C_new is
  appended. Here acknowledgements can come from members that never had the entry.

**Split brain: attempted, not reproducible.** Test `abandonedJointConfigurationDoesNotSplitTheCluster`
drives the 5-member sequence a reviewer proposed: C_old = {A, B, C} with learners D and E
(committed at index 4), and J = old {A, B, C} → new {C, D, E} appended by A at index 5.

| Step | What happens | Observed |
|---|---|---|
| 1 | Only J's Configure RPC reaches C, D, E; A crashes and loses entry 5 | C, D, E hold J in memory, their logs end at 4 |
| 2 | B is elected in term 2 under C_old (vote of C) and commits its initial entry at 5 | C, D, E **store J as committed** (stored=5) although their entry 5 is B's term-2 entry: E1 again, with learners |
| 3 | B restarts; C campaigns under J and wins term 3 with B (old majority) and D, E (new majority) | B received C's Configure before C's entries, so B adopts C's configuration |
| 4 | C commits its initial entry and leaves joint consensus: C_new at 7 | B becomes PASSIVE |
| 5 | A restarts; {A, B} cut off from {C, D, E}; B campaigns | Nothing: B is PASSIVE, A's log is behind. One leader; committed logs equal |

Why it cannot split: Zeebe sends the Configure RPC before any append of a new term, so every
member whose acknowledgement counts for a leader's commit holds that leader's configuration
first. A candidate that still has C_old needs a vote from one of those members, whose log holds
the later-term entries, so the up-to-date check rejects it. The same Configure-before-append rule
that causes E1 closes the split brain. E1 stays a membership-correctness bug: an abandoned change
is committed on followers and enacted later.

**Fix direction.** Apply configurations from log entries, as they are appended, and fall back on
truncation as now. Or keep the Configure RPC but accept it only when the follower's log holds the
entry at that index and term, and compare terms, not only indexes.

## E2 — A rejected poll raises the receiver's term and clears its leader (proven)

**Rule.** Thesis §9.6: pre-vote exists so that a server that cannot win does not disrupt the
cluster; the pre-vote changes no state on the receiver. etcd never changes the term on a
`MsgPreVote` (`raft.go:1115-1116`; test `TestRecvMsgPreVote`).

**Implementation.** `PassiveRole.onPoll` calls `updateTermAndLeader(request.term(), null)` before
it checks the log (`roles/PassiveRole.java:448`). The term is raised and the leader forgotten,
whether or not the poll is accepted. The leader's next append is then rejected with the higher
term, and the leader steps down.

**Proof.** Test `rejectedPollDoesNotChangeTheTermOfTheReceiver`: C, with an empty log and a term
two ahead, polls B.

```
poll-term: accepted=false, B term 1->3 leader=null; then A=FOLLOWER/t3
```

The poll is rejected, but B jumps to term 3 and A, a healthy leader, is deposed.

**Reach.** A member reaches a higher term through failed candidacies, for example after it got a
pre-vote quorum but not a vote quorum, or through D8. When it can reach followers again, its
first poll deposes the leader even though its log is behind. This holds even after a fix of D8.

**Fix direction.** Do not update term or leader in `onPoll`; answer with the local term, and let
the poller adopt a higher term from the response (as it does today).

## E3 — No fast backtracking (proven; optional in the thesis)

**Rule.** etcd finds the point of divergence with `findConflictByTerm` on both sides, about one
round trip per term (`raft.go:1405-1509, 1815-1824`; test `TestFastLogRejection`). Thesis §3.5
describes the same optimisation but calls it optional.

**Implementation.** A term mismatch replies `prevLogIndex - 1` (`roles/PassiveRole.java:886, 898`),
the leader retries from there (`roles/LeaderAppender.java:302-310`), and after a failure probes
are serialised (`cluster/impl/RaftMemberContext.java:201-205`).

**Proof.** Test `leaderFindsTheDivergencePointInFewRoundTrips` (5 members): B holds 60 uncommitted
entries from an old leader; the new leader C commits 60 different ones; B reconnects.

```
backtracking: divergent entries on B=60, round trips until B has C's log=75, installs to B=0
```

**Impact.** Liveness: rejoining costs one round trip per divergent entry, bounded only when the
leader switches to a snapshot (`preferSnapshotReplicationThreshold`, default 100). Divergent tails
can be as long as the uncommitted window of a leader (flow control limits it).

## E4 — Hand-off does not catch the target up first (proven, rare path)

**Rule.** Thesis §3.10: the prior leader stops accepting client requests, fully updates the target
server's log, then sends TimeoutNow. etcd does the same (`raft.go:1565-1568, 1653-1658`; tests
`TestLeaderTransferToSlowFollower`, `TestLeaderTransferIgnoreProposal`).

**Implementation.** The coordinated transfer conforms: it pauses writes and waits for catch-up
(`rebalance/CatchUpWait.java`). `handOffLeadershipTo` goes straight to TimeoutNow without either
(`rebalance/LeadershipTransferRunner.java:85-110` → `rebalance/TimeoutNowPromotion.java`).

**Proof.** Test `handOffMovesLeadershipToALaggingTarget`: B lags 20 entries; A hands off to B.

```
hand-off to lagging target: result=null leader=[2] term 1->3, 2750 ms without a leader
```

B's election fails on the log check, A steps down anyway, and C wins only in term 3 after 2.75 s
of simulated time without a leader.

**Reach.** The only production caller is the rolling-upgrade path: a leader that meets a record
from a newer broker version hands off to a member running that version
(`zeebe/broker/.../StreamProcessorTransitionStep.java:178`). Its fallback is a plain step-down, so
the cost is at most one extra election there.

## E5 — Snapshot install carries no configuration (by reading)

Thesis §5.1 / Figure 5.3: the snapshot holds the latest configuration as of its index, and the
follower loads it. `InstallRequest` has no configuration; after an install,
`reloadStoredConfiguration()` (`roles/PassiveRole.java:287` → `RaftClusterContext.java:667-681`)
reverts to the member's last stored committed configuration, dropping one received by Configure
just before. The leader resends it with the next append response, so the window is about one
heartbeat. Not demonstrated by a test.

## E6 — Check-quorum window (by reading)

Thesis §6.2: the leader steps down "if an election timeout elapses without a successful round of
heartbeats to a majority". Zeebe steps down after at least 3 failures to a member and no quorum
response for `maxQuorumResponseTimeout` (default 2× election timeout), evaluated only when a send
fails (`roles/LeaderAppender.java:98-103, 868-880`). A deposed but partitioned leader accepts
writes it cannot commit for up to twice the thesis bound. Harmless for safety today because Zeebe
serves no reads from the Raft layer; it would matter for lease-based reads.

## What conforms (thesis and etcd)

- Ongaro's single-server correction: no configuration entry before the leader has committed an
  entry of its term (`initializing()` gate, `roles/LeaderRole.java:191-200, 875-881`); one pending
  change at a time.
- Joint consensus: separate majorities for elections and commitment; C_new only after C_old,new
  commits; a leader not in C_new is excluded from quorums and steps down at commit.
- Learners (PROMOTABLE/PASSIVE) never vote or campaign; promotion gated on catch-up.
- Removed members: pre-vote rejects them once the log has moved on; a probe showed no disruption.
- Leader no-op at term start; commit only from the current term; leader flushes before counting
  itself (thesis §10.2.1 satisfied conservatively).
- Coordinated leadership transfer: pause, catch-up, TimeoutNow; TimeoutNow only from the current
  leader and term.
- Lower-term append from a deposed leader is answered with the higher term (etcd's checkQuorum
  recovery case).
- InstallSnapshot: matching (index, term) keeps the log; chunks reset the election timer.

Not applicable: client sessions and ReadIndex/lease reads (§6.3–6.4) are not in the Raft layer;
copy-on-write snapshotting (§5.1.1–5.1.2) lives in the snapshot store and engine, not reviewed.

## How etcd handles the first-pass deviations

| # | etcd |
|---|---|
| D1 | Every message carries a term; a snapshot is answered with a `MsgAppResp` carrying the follower's term; a higher term deposes the leader before any handler runs |
| D2 | The append response is sent only after the entries are durable; a storage error is fatal |
| D3 | One `HardState{Term, Vote, Commit}` record |
| D4 | Commit is part of `HardState`; nothing at or below commit is ever truncated |
| D5 | `prevLogIndex < committed`: reply with the commit index, leave the log alone |
| D6 | A higher-term snapshot turns the leader into a follower before the handler runs |
| D7 | A same-term append, heartbeat or snapshot turns a (pre-)candidate into a follower |
| D8 | Votes and pre-votes are ignored while the leader lease is valid, except for a forced transfer |
| D9 | Lower-term snapshot messages are dropped before any snapshot state is touched |
| D10 | The up-to-date check falls back to the snapshot's (index, term) |
| D11 | Snapshot, `HardState` and entries are persisted together before acting on them |

## How to reproduce

From the worktree `.worktree/raft-verification` (local branch `pg/raft-paper-verification`):

```
./gradlew --console=plain -Pskip.fe.build :zeebe-atomix-cluster:test --tests RaftThesisConformanceTest
```

Expected: 5 tests, 4 failures (E1–E4) and 1 pass (the split-brain attempt), each printing `PROBE` lines.

Method: two independent read-only reviews (thesis chapter by chapter; etcd handler by handler),
then every candidate behaviour verified on the real code with the deterministic harness before it
is reported as proven. Limits as in the first pass: deterministic harness, not a real cluster;
reach statements are arguments, not measurements.
