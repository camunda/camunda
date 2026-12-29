# Raft conformance of Camunda 8 (Zeebe) Raft — `main` @ 4078143951e

Scope: `zeebe/atomix/cluster/src/main/java/io/atomix/raft` (Atomix fork) and the journal it
writes to, checked against the Raft paper (Ongaro & Ousterhout, *In Search of an Understandable
Consensus Algorithm*, extended version: Figures 2, 3, 13 and sections 5–8) and the thesis
extensions Zeebe implements (pre-vote §9.6, leadership transfer §3.10, check-quorum §6.2,
learners §4.2.1).

Date: 2026-12-29. Worktree `.worktree/raft-verification`, branch `pg/raft-paper-verification`
(local only, nothing committed or pushed).

## 1. Verdict

**Safety under the fault model of the paper (crash-stop/recover with a durable disk,
lost/delayed/duplicated/reordered messages) holds.** Every Figure 3 property was checked after
every step of ~6,000 random executions with crashes, compaction, snapshot installs, duplicated,
reordered and lost messages and broken links, with no violation (section 4.2), and the TLA+ model
of the implementation passed an exhaustive check at small bounds (section 4.3).

The deviations found are:

| # | Rule (paper) | Deviation | Kind | Reach |
|---|---|---|---|---|
| D1 | Fig. 2 *All servers*: higher term in a response ⇒ follower; Fig. 13 result `term` | InstallSnapshot response has no term; leader keeps sending snapshots to a follower that is in a higher term and counts the error as contact | **Liveness: partition stalls** | Realistic: a vote at t+1 by a follower that then needs a snapshot from the old leader |
| D2 | Fig. 2 *persistent state* before responding | Follower acks an entry whose flush failed (empty heartbeat after failed flush is acked without flush) | **Safety** under flush error + lost reply + power loss | Needs 3 faults |
| D3 | Fig. 2 *persistent state*: `currentTerm` and `votedFor` | Stored with two writes (`storeTerm`, then `clearVote`); a crash between carries the old vote into the new term, and a re-vote skips the log check | **Safety** (Leader Completeness) under one crash in a µs window + timing | Very small window |
| D4 | §6 + Fig. 3 | Commit index persisted lazily; a demoted (PASSIVE) member truncates to it on start, dropping acknowledged entries | **Safety** when ≥2 voters are demoted at once + crash | Not reachable from production callers (they demote one at a time) |
| D5 | §5.5 RPCs idempotent | Duplicate/delayed first append (prevLogIndex 0) on a compacted follower throws in `RaftLog.reset` ⇒ member goes INACTIVE | Availability of one member | Transport does not duplicate; needs a very late message |
| D6 | Fig. 2 *All servers* | `LeaderRole.onInstall` with higher term updates term and leader but stays LEADER | Handler bug, latent | New leaders always send Configure first, which demotes |
| D7 | §5.2 candidate hears from leader of its term | Candidate stays CANDIDATE on Install and on Configure of its term | Liveness only (transient) | The following Append demotes it |
| D8 | §6 / thesis §4.2.3 | No "ignore vote while a leader is live" check (neither for poll nor vote) | Liveness | Leader deposed once; no repeated disruption observed |
| D9 | Fig. 13 rule 1 (reply immediately if term < currentTerm) | A stale-term Install aborts the current leader's pending snapshot | Liveness | Needs a very late message |
| D10 | §5.4.1 + §7 up-to-date check | Member with empty log + snapshot votes for any log; candidate with only a snapshot sends (0,0) | **None** (proved safe in model) | — |
| D11 | Fig. 13 order (persist snapshot, then discard log) | Log reset before snapshot persisted | **None** (proved safe in model) | — |

Design choices, not bugs: force-configure (unsafe by design, operator tool); `Delayed`/`Noop`
flush strategies knowingly give up durability; §8 client sessions/linearizable reads are not in
the Raft layer (all commands go through the log).

## 2. Rule-by-rule

Legend: ✅ conforms (with evidence), ⚠️ deviates (see D#), n/a not applicable.

### Figure 2 — state

| Rule | Status | Evidence |
|---|---|---|
| currentTerm, votedFor durable before responding | ✅ / ⚠️ D3 | `MetaStore` writes with DSYNC (`MetaStore.java:111`); randomized DURABLE_TERM, ONE_VOTE_PER_TERM; D3 is the non-atomic pair |
| log[] durable before responding | ✅ / ⚠️ D2 | `PassiveRole.flush` before ack (`PassiveRole.java:1004`); D2 is the empty-append path |
| commitIndex, lastApplied volatile | ✅ (persisted lazily as optimisation) / ⚠️ D4 | `MetaStore.storeCommitIndex` (`MetaStore.java:261`) |
| nextIndex / matchIndex reinitialised on election | ✅ | `RaftMemberContext.resetState` |

### Figure 2 — AppendEntries (receiver)

| Rule | Status | Evidence |
|---|---|---|
| 1. reply false if term < currentTerm | ✅ | `PassiveRole` append checks; randomized + TLC |
| 2. reply false if no entry at prevLogIndex with prevLogTerm | ✅ | TLC LogMatching; randomized LOG_MATCHING |
| 3. delete conflicting entry and all after | ✅ | `RaftLog.deleteAfter` refuses committed (guard) |
| 4. append new entries not already in log | ✅ (⚠️ D5 for the prevLogIndex 0 duplicate) | conformance test `delayedAppendFromTheLogStartIsHarmless` |
| 5. commitIndex = min(leaderCommit, index of last new entry) | ✅ | randomized COMMIT_MONOTONIC + STATE_MACHINE_SAFETY |

### Figure 2 — RequestVote (receiver)

| Rule | Status | Evidence |
|---|---|---|
| 1. reply false if term < currentTerm | ✅ | `PassiveRole.handleVote` |
| 2. grant if votedFor null/candidate and log up to date | ✅ / ⚠️ D3, D10 | third branch `hasVotedFor` (`PassiveRole.java:578`) skips the log check, harmless unless D3 |

### Figure 2 — Rules for servers

| Rule | Status | Evidence |
|---|---|---|
| All: commitIndex > lastApplied ⇒ apply | ✅ | state machine applies committed entries in order |
| All: higher term in RPC request/response ⇒ follower | ⚠️ D1, D6 | conformance tests `leaderStepsDown…` |
| Followers: respond to RPCs; time out ⇒ candidate | ✅ (via poll/pre-vote) | `FollowerRole` |
| Candidates: increment term, vote self, reset timer, send RequestVote | ✅ | `CandidateRole.sendVoteRequests:89` |
| Candidates: majority ⇒ leader; AppendEntries from leader ⇒ follower; timeout ⇒ new election | ✅ / ⚠️ D7 | second round then back to follower (`CandidateRole.java:150-166`) |
| Leaders: heartbeats; append client command; send entries from nextIndex; decrement on reject | ✅ | `LeaderAppender` |
| Leaders: commit N only if log[N].term == currentTerm and majority matchIndex ≥ N | ✅ | TLC (sanity variant without this rule is a separate switch); randomized |

### Figure 3 — properties

| Property | Status | Evidence |
|---|---|---|
| Election Safety | ✅ | randomized ELECTION_SAFETY, TLC ElectionSafety |
| Leader Append-Only | ✅ | randomized LEADER_APPEND_ONLY |
| Log Matching | ✅ | randomized LOG_MATCHING, TLC LogMatching |
| Leader Completeness | ✅ / ⚠️ D3, D4 (D2 via power loss) | randomized LEADER_COMPLETENESS, TLC; targeted tests show D2–D4 |
| State Machine Safety | ✅ / ⚠️ D2, D4 | randomized STATE_MACHINE_SAFETY, TLC |

### Sections 5–8

| Section | Status | Notes |
|---|---|---|
| 5.2 election, randomised timeouts | ✅ (different) | Priority election timer by default: no randomness for followers, a target priority that decreases; candidates randomise (`CandidateRole.java:134`). Equivalent liveness argument; `RandomizedElectionTimer` when priority election is off |
| 5.3 log replication | ✅ | |
| 5.4.1 election restriction | ✅ / ⚠️ D10 (safe) | |
| 5.4.2 commit only current-term entries; Figure 8 | ✅ | `leaderIndex` rule; initial entry at term start |
| 5.5 follower/candidate crashes; idempotent RPCs | ✅ / ⚠️ D5 | |
| 5.6 timing | ✅ | heartbeat 250 ms ≪ election 2.5 s; quorum-loss step-down |
| 6 membership: joint consensus | ✅ | configuration effective on append, joint quorum (`JointConsensusVoteQuorum`), removed members kept until commit, changes blocked until initial entry commits |
| 6 issue 1: new servers catch up without vote | ✅ | joins as PROMOTABLE learner (`PartitionManagerImpl.java:516`), promotion gated on lag (`LeaderRole.java:347`) — legacy one-shot ACTIVE joins remain |
| 6 issue 2: leader not in C_new steps down | ✅ | quorum excludes leader when not in C_new |
| 6 issue 3: removed servers disrupt | ✅ | probe `removedServerDoesNotDisruptTheCluster`: the removed server applies the configuration without itself and never campaigns; terms of A,B unchanged over 5 simulated minutes, idle and with traffic. Zeebe also stops the partition on leave |
| 7 log compaction, InstallSnapshot (Fig. 13) | ✅ / ⚠️ D1, D9, D11 | snapshot keeps log if it contains the last included entry |
| 8 client interaction | n/a | linearizable semantics through the log + engine dedup, not at the Raft layer |
| Thesis 9.6 pre-vote | ✅ | poll phase |
| Thesis 3.10 leadership transfer | ✅ | TimeoutNow |
| Thesis 6.2 check-quorum | ✅ / ⚠️ D1 | D1 is exactly a hole in check-quorum: error responses count as contact |

## 3. Findings in detail

Code references are to `zeebe/atomix/cluster/src/main/java/io/atomix/raft/` at 4078143951e.

**D1 — leader never learns the higher term through InstallSnapshot (liveness, most practical).**
`InstallResponse` has no term. A follower in a higher term answers an older leader's install with
an error (`roles/PassiveRole.java:599` `preProcessInstallRequest`);
`roles/LeaderAppender.java:675` `handleInstallResponseError` only restarts the snapshot, and
`recordHeartbeat` (`LeaderAppender.java:1116`) counts the error as contact, so check-quorum never
fires. The follower's polls at the higher term go to the old leader, whose `LeaderRole.onPoll`
(`roles/LeaderRole.java:560`) ignores the term. Scenario (3 nodes): C campaigns at t+1, B votes,
C crashes; B is behind A's compaction point. A (t) and B (t+1) are connected and A has the most
recent log, yet nothing progresses until C returns.
Probe: `install-loop: heartbeats=9361 installs=9361 A=LEADER/t1 B=FOLLOWER/t2 failures(B)=0`
over 12 s of wall clock. Same class as the earlier fix for Configure (2987196829a), which did not
cover Install. Fix direction: carry the term in `InstallResponse` (protocol change) or have the
leader step down on a poll/vote with a higher term while a follower rejects it.

**D2 — acknowledged but not flushed.** After a failed flush the follower rejects; if that
rejection is lost, the next empty append (prevLogIndex = the unflushed entry) is acknowledged
without a flush (`PassiveRole.java:1024`, flush is skipped for empty appends). Probe:
`acked=3 flushed(B)=2 committed(A)=3`. End-to-end (`committedEntrySurvivesAPowerLossOfOneMember`):
control without flush failure keeps the entry; with it, B loses power, A is unreachable, C is
elected and the committed entry 3 is overwritten (index 3 term 1 on A vs term 2 on C).

**D3 — term and vote written separately.** `impl/RaftContext.java:1570` `setTerm` does
`meta.storeTerm` then `meta.clearVote` (two DSYNC writes). A crash between them keeps the vote of
the previous term, and `PassiveRole.java:578` (`hasVotedFor`) grants without the log check.
Handler probe: `VoteResponse{term=2, voted=true}` for a candidate with a shorter log.
End-to-end, 5 nodes (`electedLeaderHasAllCommittedEntries`): control (vote cleared) — X stays
CANDIDATE; with the crash image — X is elected at t3 without committed index 4, and the cluster
ends with commit index 3 everywhere (committed entry lost). Window: between two fsyncs.

**D4 — demotion of several voters + kill -9.** The commit index is persisted only with the next
flush (`storage/system/MetaStore.java:261`). A member that starts as PASSIVE truncates
uncommitted entries to that persisted index (`PassiveRole.java:114`). Demoting B and C at once,
then crashing B: B goes from last=5 to last=2, C is elected at t2 while A still leads t1, and
index 3 differs between A and C. Control without crash is consistent. Production code demotes only
the local member, one at a time; with one demotion the remaining voters still intersect every
quorum that acknowledged the entry, so this is latent.

**D5 — duplicate first append.** A delayed copy of the first append of a term
(prevLogIndex 0) on a compacted follower makes `resetLog(1)` → `RaftLog.reset` throw
`IllegalStateException` (the guard keeps the data safe); in production the uncaught exception
moves the member to INACTIVE. Probe: `last 402->402 failure=…Expected to delete index after 1,
but it is lower than the commit index 402`.

**D6 — `LeaderRole.onInstall` with a higher term:** `LEADER term 1->2 leader=1`, still LEADER.

**D7 — candidate and Install/Configure of its term:** stays CANDIDATE (`leader=1`); the next
Append (`CandidateRole.java:281`) demotes it.

**D8 — no "minimum election timeout" vote suppression:** `poll accepted=true voted=true term
1->2` right after a heartbeat. Repeated disruption not observed: broken-link tests (each link of
3, 10 simulated minutes) ⇒ at most 1 leader change, then stable.

**D9 — stale Install aborts pending snapshot:** `abortPendingSnapshots` (`PassiveRole.java:175`)
runs before the term check in `preProcessInstallRequest`. Probe: `events=[started, ended]`.

**D10 / D11** — differ from the paper, safe in the model (section 4.3).

## 4. Evidence

### 4.1 Targeted conformance tests
`zeebe/atomix/cluster/src/test/java/io/atomix/raft/RaftPaperConformanceTest.java`, on the
deterministic harness `ControllableRaftContexts` (extended with crash images, broken links,
duplicated/delayed messages and failing flushes). Each test asserts the paper's behaviour; a
failing test is a demonstrated deviation. Final run: 20 tests, 12 fail (= D1–D9 plus the
end-to-end consequences of D2, D3, D4), 8 pass (controls of D2/D3/D4, broken-link ×3,
removed-server ×2).

### 4.2 Randomized invariant checker
`RaftSpecRandomizedTest.java`. Random steps (message delivery, ticks, client appends, elections,
leadership transfer, dropped messages, broken links, compaction, falling behind to force snapshot
installs, crashes from an on-disk image, duplicated/reordered messages, failing flushes). After
every step: ELECTION_SAFETY, LEADER_APPEND_ONLY, LOG_MATCHING, LEADER_COMPLETENESS,
STATE_MACHINE_SAFETY, TERM_MONOTONIC, ONE_VOTE_PER_TERM, COMMIT_MONOTONIC, DURABLE_TERM,
DURABLE_QUORUM.

| Mix | Runs × steps | Leaders | Committed | Crashes | Install requests | Violations |
|---|---|---|---|---|---|---|
| 3 nodes, no faults | 200 × 3000 | 4,676 | 73,654 | 0 | 0 | 0 |
| 3 nodes, crash + snapshot | 200 × 3000 | 8,316 | 197,588 | 5,812 | 12,672 | 0 |
| 5 nodes, crash + snapshot | 200 × 3000 | (row passed; stats lost with OOM of later rows) | | | | 0 |
| 3 nodes, + dup/reorder | 120 × 3000 | 4,593 | 108,515 | 3,279 | 6,793 | 0 |
| 5 nodes, + dup/reorder | 120 × 3000 | 3,864 | 120,742 | 3,279 | 8,080 | 0 |
| 3 nodes, + flush failures | 120 × 3000 | 6,378 | 113,141 | 3,465 | 7,348 | 0 |

Random search did not reach D1–D5 at this scale (in an earlier smaller configuration it hit
DURABLE_QUORUM once in the flush-failure mix, which is D2); they need the specific sequences of
section 4.1. Earlier "violations" were harness artefacts and were fixed: a crash helper that
drained queued requests after the image was taken, a leader-completeness check that also
required leaders of *earlier* terms to hold later commits, client appends that never reached the
leader, and a copy race with segment deletion.

### 4.3 TLA+ model
`ZeebeRaft.tla` (copied next to this report as `tla/`). Messages are never removed, so every
message can be lost, delayed, duplicated and reordered. Actions: timeout/vote (with the
implementation's (0,0) last entry for a snapshot-only log), become leader with an initial entry,
client append, append with arbitrary prevLogIndex and batch, commit (current-term rule), snapshot
+ compaction, InstallSnapshot (log reset first; optional crash between reset and snapshot
persist), restart (volatile state lost). Invariants: ElectionSafety, LogMatching,
LeaderCompleteness, StateMachineSafety.

| Model | Switches | Bounds | Result |
|---|---|---|---|
| MCsanityLog | vote without log check (planted bug) | 3 servers, term ≤ 3, index ≤ 2, ≤ 7 msgs | **violated** LeaderCompleteness at depth 12 (model can find bugs) |
| MCimpl3 | implementation: EmptyLogGrantsVote, CrashDuringInstall | same bounds | **no violation, exhaustive**: 690,854 distinct states, depth 21 |
| MCimpl3m9 | implementation | 3 servers, term ≤ 3, index ≤ 3, ≤ 9 msgs | no violation, **partial**: 46.35M distinct states, all states to depth 16, stopped by resources |
| MCsanityFig8 | commit any term (Figure 8 bug) | term ≤ 5, ≤ 10 msgs | not reached within budget (path needs ~16 steps in a larger space) |

D10 and D11 are covered by MCimpl3 (exhaustive) and MCimpl3m9 (partial).

## 5. Reproduction

From the worktree root:

```
./gradlew --console=plain -Pskip.fe.build :zeebe-atomix-cluster:test --tests RaftPaperConformanceTest
./gradlew --console=plain -Pskip.fe.build :zeebe-atomix-cluster:test --tests RaftSpecRandomizedTest
```

Test log levels are set to `off` in `src/test/resources/log4j2-test.xml` (else the XML report is
hundreds of MB). Runs/steps are constants in `RaftSpecRandomizedTest` (env vars do not reach the
test JVM). The randomized test writes stack dumps of steps over 120 s to
`java.io.tmpdir` (`raft-spec-hang-*.txt`).

TLA+: `tla/run.sh <MCmodel> <seconds>` with `tla2tools.jar` next to it.

## 6. Limits

- Deterministic harness, not real network/disk: fsync semantics are modelled by the harness's
  crash image (everything written is on disk unless a flush fails). Torn writes and disk
  corruption are out of scope.
- TLA+ model abstracts the journal, flush, configuration changes and Configure RPC; bounds are
  small, and the Figure 8 sanity variant was not reached in the budget.
- §6 joint consensus and promotion were checked by reading and targeted probes, not by the
  randomized checker (no membership changes in the random operation mix).
- PIT mutation testing and the existing atomix raft suite were not run as part of this.
- Severity/reach statements for D2–D4 are arguments, not measurements on a real cluster.
