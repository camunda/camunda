# Raft review guidelines

> **Audience:** engineers and agents who write or review changes to Zeebe's Raft
> (`zeebe/atomix/cluster/src/main/java/io/atomix/raft/`).

Zeebe's Raft started as Atomix's and has since grown its own protocol: poll, Configure, member
types, coordinated transfer, incarnation and fencing. No specification of that protocol exists.
These rules are the closest thing: what a change must preserve, the fault that breaks it, and the
places where the code already breaks it today.

A finding under these rules is a **hypothesis** until a deterministic test makes it **proven**
(see [section 3](#3-evidence)).

## Table of contents

- [1. Scope](#1-scope)
- [2. How to read a rule](#2-how-to-read-a-rule)
- [3. Evidence](#3-evidence)
- [4. Fault scenarios](#4-fault-scenarios)
- [5. Zeebe's protocol additions](#5-zeebes-protocol-additions)
- [6. Rules](#6-rules)
- [7. Known deviations](#7-known-deviations)
- [Sources](#sources)

## 1. Scope

Code under `io.atomix.raft`: roles, the leader appender, the cluster context, storage of term,
vote, commit index and configuration, snapshot replication and leadership transfer. SWIM and
messaging are out of scope. Incarnation and fencing are in scope, but no conformance test covers
them yet, so every finding about them is a hypothesis.

## 2. How to read a rule

Every rule has the same parts: the rule, **Look for**, **Fault**, **Does not apply when**,
**Known deviations** and **Sources**. A known deviation is a place where the code on `main`
already breaks the rule. A change that touches one either keeps it as it is, on purpose, or fixes
it; a review says which. A known deviation is not a new finding.

## 3. Evidence

A finding is **proven** when a test in `src/test/java/io/atomix/raft/` drives the schedule with
`ControllableRaftContexts` and fails on the changed code. The harness delivers each message, runs
each timer and fails each flush on request, so the schedule is exact and repeatable:

1. Build the cluster: `new ControllableRaftContexts(n)` (or with a config callback), `setup`.
2. Elect: `tickElectionTimeout(member)`, then deliver with `processAllMessage()` and
   `runUntilDone()` in rounds.
3. Drive the schedule: `processNextMessage`, `tickHeartbeatTimeout`, `failNextFlush`, `restart`,
   `restartWithDataLoss`, `snapshotAndCompact`, `join`/`promote`/`demote`/`leave`,
   `transferLeadershipTo`. Drop a message by not delivering it.
4. Assert the rule, for example `assertAtMostOneLeader`, `assertAllLogsEqual`,
   `assertNoDataLoss`, or the role, term and configuration of a member.

Without such a test, a review comment states the claim as a hypothesis, names the schedule that
would prove it, and names the Zeebe-specific steps it relies on. Check those steps against
[section 5](#5-zeebes-protocol-additions) first: Configure in particular breaks many failure
chains that hold for the paper's Raft.

## 4. Fault scenarios

Walk a change through each scenario. The rules refer to them by label.

### F1 Crash before a flush

A member stops after it wrote data but before the flush, or between two flushes, and restarts
with what reached the disk. Raft keeps term, vote, commit index and configuration in the meta
store and the log in the journal; they are flushed separately.

### F2 Failed flush

The journal flush throws. The member must not act as if the data were durable.

### F3 Lost, late or duplicated message

Any request or response is dropped, arrives after newer ones, or arrives twice. A late message
can come from an older term or an older leader.

### F4 One broken link

Two members cannot talk; every other pair can. Each side keeps working with the rest.

### F5 Newer term in the middle of an exchange

A request or response carries a higher term than the receiver's, including on Install, Configure
and Poll, and including responses that report an error.

### F6 Configuration change in flight

A leader appends a configuration entry (joint or final) and crashes, loses leadership or is
partitioned before it commits. The next leader may not have the entry.

### F7 Snapshot install racing appends

A member receives snapshot chunks while appends, a newer leader's install or a compaction happen.

### F8 Restart with data loss

A member restarts with an empty disk and a new incarnation.

## 5. Zeebe's protocol additions

These differ from the paper on purpose. A review checks a change against them, not against the
paper's version.

- **Configure before append.** In a new term, the leader sends its current configuration to each
  member before any append (`LeaderAppender#appendEntries`, when the member's configuration term
  or index is behind). So every member that acknowledges an entry of a leader already holds that
  leader's configuration. This is why the follower-side configuration deviation (E1) does not
  split the cluster.
- **Poll** is a pre-vote. Its purpose is that a member that cannot win does not disturb a working
  leader.
- **Member types.** Only ACTIVE members vote and count for the quorum. PROMOTABLE members are
  caught up before promotion; PASSIVE members only replicate. Membership changes go through a
  joint configuration.
- **Check-quorum.** A leader steps down after `maxQuorumResponseTimeout` without responses from
  a quorum (when unset: twice the election timeout), evaluated when a request fails
  (`LeaderAppender#failAttempt`).
- **Commit index persistence.** The commit index is written to the meta store buffer and reaches
  disk with the next flush (`MetaStore#storeCommitIndex`).
- **Transfer and hand-off.** Coordinated transfer catches the target up before it hands over.
  `handOffLeadershipTo` does not; its only caller is the rolling-upgrade path
  `StreamProcessorTransitionStep#onRecordFromNewerVersion`.
- **Incarnation and fencing.** A response from an unexpected incarnation counts as a failed
  request, for the quorum, the votes, the match index and the term
  (`RaftContext#responseError`). A fenced incarnation turns INACTIVE for good.

## 6. Rules

### 6.1 Handle the term before anything else

Every request and every response, error responses included, is checked for a higher term first.
On a higher term the receiver updates its term and becomes a follower before it handles the
message. A candidate that hears from the leader of its own term becomes a follower.

- **Look for:** a new RPC, response type or handler; an early return or error path before the
  term check; a response that carries no term; a role that updates term and leader but keeps its
  role.
- **Fault:** F5, F3.
- **Does not apply when:** the message is a poll; polls never change the receiver's term (rule
  6.5).
- **Known deviations:** D1, D6, D7.
- **Sources:** Raft paper, Figure 2 (Rules for all servers) and §5.2; thesis §3.3, §3.4.

### 6.2 Persist before you acknowledge

A member answers success to an append only for entries that are durable on its disk, and
persists term and vote in one atomic write before it answers a vote or poll.

- **Look for:** a success path that skips the flush (for example, a request without entries that
  matches an entry whose flush failed); a failed flush that leaves the entry in the log; term and
  vote written by separate calls; a new persisted field written apart from the state it guards.
- **Fault:** F1, F2 combined with F3.
- **Does not apply when:** the data is derived and rebuilt from the log on start.
- **Known deviations:** D2, D3, D11 (safe).
- **Sources:** Raft paper, Figure 2 (Persistent state); thesis §3.8.

### 6.3 Never drop what may be committed

No path truncates, resets or deletes log entries a member has acknowledged and that may be
committed, including on start, on a type change and on snapshot install.

- **Look for:** truncation on start or on a type change; truncation bounded by a persisted commit
  index that lags behind (`MetaStore#storeCommitIndex`); `resetLog` or `deleteLogAfter` on a new
  path; demoting several voters in one change.
- **Fault:** F1, F6.
- **Does not apply when:** the entries are above the highest index the member ever acknowledged.
- **Known deviations:** D4.
- **Sources:** Raft paper, Figure 3 (Leader Completeness) and §6; thesis §4.1.

### 6.4 Make every RPC harmless to repeat or to receive late

A duplicated, delayed or reordered request leaves the receiver's log, snapshot, role and term as
they were, and its response still lets the sender make progress.

- **Look for:** a handler that acts on `prevLogIndex` 0 or on the start of the log; snapshot
  state discarded before the term check; an exception on an unexpected but legal message, which
  in production turns the member INACTIVE.
- **Fault:** F3, F7.
- **Does not apply when:** never.
- **Known deviations:** D5, D9.
- **Sources:** Raft paper §5.5 and Figure 13 (rule 1); thesis §3.7.

### 6.5 Keep elections from disturbing a working leader

Polls never change the receiver's state. A vote is granted only to a candidate whose log is at
least as up to date as the voter's, with no branch that skips that check. A member that heard
from a live leader within the election timeout ignores polls and votes.

- **Look for:** term or leader updates in the poll path; a vote branch that grants without the log
  check (for example, "already voted for this candidate"); an up-to-date check that ignores the
  snapshot; changes to election timers or priority election.
- **Fault:** F4, F1.
- **Does not apply when:** the election was requested by a leadership transfer.
- **Known deviations:** D3 (vote branch), D8, D10 (safe), E2.
- **Sources:** Raft paper §5.4.1 and §6; thesis §4.2.3, §9.6; etcd raft `Step`.

### 6.6 Take configuration from the log

A member uses the latest configuration in its log (or in its snapshot) and falls back when that
entry is removed. Only an entry that is in the member's log becomes its committed configuration.

- **Look for:** a configuration adopted from an RPC without the matching log entry; configuration
  comparisons by index without term; a snapshot install that keeps or reloads a configuration
  other than the snapshot's; more than one uncommitted change at a time.
- **Fault:** F6, F7.
- **Does not apply when:** the configuration comes from `RaftServer#forceConfigure`,
  which removes unreachable members when there is no leader and is unsafe by design.
- **Known deviations:** E1, E5.
- **Sources:** Raft paper §6 and §7; thesis §4.1, §5.1; etcd raft `applyConfChange`.

### 6.7 Count a member only on a real answer

The leader counts a member for check-quorum, the commit quorum and the match index only on a
successful response from the incarnation the configuration expects.

- **Look for:** an error response recorded as contact (`recordHeartbeat`); new response types
  that bypass `RaftContext#responseError`; changes to `maxQuorumResponseTimeout` or to when
  check-quorum is evaluated.
- **Fault:** F5, F8, F4.
- **Does not apply when:** never.
- **Known deviations:** D1 (error counted as contact), E6.
- **Sources:** thesis §6.2; etcd raft `checkQuorum`.

### 6.8 Hand leadership only to a caught-up member

A transfer sends TimeoutNow only once the target's log matches the leader's, and the leader
stops accepting new entries meanwhile.

- **Look for:** a new caller of `handOffLeadershipTo`; transfer paths that skip the catch-up.
- **Fault:** F3.
- **Does not apply when:** the transfer is coordinated (`LeadershipTransferRunner`).
- **Known deviations:** E4.
- **Sources:** thesis §3.10; etcd raft `MsgTransferLeader`.

## 7. Known deviations

Found on `main` `4078143951e` against the Raft paper (D), Ongaro's thesis and etcd raft (E).
"Proven" means a test asserts the reference behaviour and fails on that commit; the tests are
`RaftPaperConformanceTest` and `RaftThesisConformanceTest` on branch
`pg/raft-paper-verification`. No issue tracks them yet, and none is classified as intended or as a
bug: that is the next decision.

|  #  |   Rule   |                                                             Where                                                             |                                     Consequence                                     |                  Status                   |
|-----|----------|-------------------------------------------------------------------------------------------------------------------------------|-------------------------------------------------------------------------------------|-------------------------------------------|
| D1  | 6.1, 6.7 | `InstallResponse` has no term; `LeaderAppender#handleInstallResponseError` restarts the snapshot; the error counts as contact | Partition stalls until a crashed member returns                                     | Proven, high (liveness)                   |
| D2  | 6.2      | `PassiveRole#flush` skipped for a request without entries                                                                     | Committed entry lost (flush error, lost reply, power loss)                          | Proven, medium (safety)                   |
| D3  | 6.2, 6.5 | `RaftContext#setTerm` writes term and vote separately; `PassiveRole#handleVote` `hasVotedFor` branch skips the log check      | Leader without a committed entry                                                    | Proven, low–medium (safety)               |
| D4  | 6.3      | PASSIVE start truncates to the lagging persisted commit index (`truncateUncommittedEntries`)                                  | Acknowledged entries dropped after demoting several voters and a crash              | Proven, low (safety, latent)              |
| D5  | 6.4      | Late first append of a term calls `resetLog(1)`; the guard throws, uncaught                                                   | Member turns INACTIVE                                                               | Proven, low                               |
| D6  | 6.1      | `LeaderRole#onInstall` updates the term, keeps LEADER                                                                         | Leader role in a newer term                                                         | Proven, low (masked)                      |
| D7  | 6.1      | `InactiveRole#onConfigure`, `PassiveRole#onInstall` keep a candidate's role                                                   | Candidate stays candidate                                                           | Proven, low                               |
| D8  | 6.5      | No leader-liveness check in poll or vote                                                                                      | One broken link deposes a live leader                                               | Proven, low                               |
| D9  | 6.4      | `PassiveRole#onInstall` aborts the pending snapshot before the term check                                                     | Current leader's snapshot transfer aborted                                          | Proven, low                               |
| D10 | 6.5      | Up-to-date check ignores the snapshot                                                                                         | Votes for an emptier log; shown safe                                                | Differs, safe                             |
| D11 | 6.2      | Log reset before the snapshot is persisted                                                                                    | Shown safe                                                                          | Differs, safe                             |
| E1  | 6.6      | `RaftClusterContext#configure` adopts the Configure RPC's configuration; index-only comparison                                | An abandoned membership change is committed on a follower and enacted when it leads | Proven, membership safety                 |
| E2  | 6.5      | Poll raises the receiver's term and clears its leader                                                                         | A member that cannot win deposes a working leader                                   | Proven, liveness                          |
| E3  | —        | One round trip per divergent entry (no conflict-term backtracking)                                                            | Slow rejoin after a long divergent tail                                             | Proven, liveness (optional in the thesis) |
| E4  | 6.8      | `handOffLeadershipTo` sends TimeoutNow at once                                                                                | Extra election, seconds without a leader                                            | Proven, availability (rare path)          |
| E5  | 6.6      | `InstallRequest` carries no configuration; the follower reloads its stored configuration after install                        | Older membership view for about a heartbeat                                         | By reading                                |
| E6  | 6.7      | Check-quorum after 2× election timeout, only on failed requests                                                               | Longer window for a deposed leader                                                  | By reading, harmless without Raft reads   |

## Sources

- Ongaro and Ousterhout, *In Search of an Understandable Consensus Algorithm (Extended Version)*,
  2014.
- Ongaro, *Consensus: Bridging Theory and Practice*, PhD thesis, Stanford, 2014.
- etcd raft, `github.com/etcd-io/raft`.

