# Zeebe Raft: where it deviates from the Raft paper

Code under test: `main` @ `4078143951e`, `zeebe/atomix/cluster/src/main/java/io/atomix/raft/`
(all code paths below are relative to it). Reference: Ongaro & Ousterhout, *In Search of an
Understandable Consensus Algorithm (Extended Version)*: Figures 2, 3 and 13, sections 5–7.

Every deviation below is demonstrated by a test that asserts the paper's rule and fails on the
current code (`zeebe/atomix/cluster/src/test/java/io/atomix/raft/RaftPaperConformanceTest.java`,
deterministic harness `ControllableRaftContexts`). Where the deviation can lose data, an
end-to-end test shows the consequence, next to a control run without the fault, which passes.

Outside these cases, the Raft safety properties (Figure 3) held: no violation in random
executions with crashes, compaction, snapshot installs and lost, duplicated and reordered
messages, nor in a TLA+ model of the implementation checked exhaustively at small bounds.

## Summary

| # | Paper rule | Consequence | Faults needed | Severity |
|---|---|---|---|---|
| D1 | Higher term in a response ⇒ step down (Fig. 2); InstallSnapshot returns `term` (Fig. 13) | Partition stalls: no leader can make progress | One crash at a bad moment | **High (liveness)** |
| D2 | Persist log entries before responding (Fig. 2) | Committed entry lost | Flush error + lost reply + power loss | **Medium (safety)** |
| D3 | `currentTerm`/`votedFor` persisted before responding (Fig. 2) | Leader elected without a committed entry ⇒ entry lost | Crash between two fsyncs + timing | **Low–medium (safety)** |
| D4 | Leader Completeness (Fig. 3) across a membership change | Acknowledged entries dropped, split brain | ≥ 2 voters demoted at once + crash | **Low (safety, latent)** |
| D5 | RPCs are idempotent (§5.5) | Member goes INACTIVE | Very late duplicate append | Low (availability) |
| D6 | Higher term in a request ⇒ step down (Fig. 2) | Leader keeps LEADER role in a newer term | — (masked) | Low (latent) |
| D7 | Candidate returns to follower on hearing the leader of its term (§5.2) | Candidate stays candidate briefly | Lost append | Low (liveness) |
| D8 | Ignore RequestVote within the election timeout of hearing a leader (§6) | Live leader deposed | One partial link failure | Low (liveness) |
| D9 | InstallSnapshot: reply immediately if `term < currentTerm` (Fig. 13, rule 1) | Current leader's snapshot transfer aborted | Very late stale install | Low (liveness) |

Two further differences turned out to be safe: D10 and D11 at the end.

---

## D1 — The leader never learns of a higher term through InstallSnapshot

**Paper.** Figure 2, *Rules for Servers, All Servers*: "If RPC request or response contains term
T > currentTerm: set currentTerm = T, convert to follower". Figure 13, InstallSnapshot results:
"term: currentTerm, for leader to update itself".

**Implementation.**
- `InstallResponse` carries no term.
- A follower that is already in a higher term answers the old leader's install with an error
  (`roles/PassiveRole.java:599`, `preProcessInstallRequest`).
- The leader's `LeaderAppender.handleInstallResponseError` (`roles/LeaderAppender.java:675`)
  only restarts the snapshot.
- `recordHeartbeat` (`LeaderAppender.java:1116`) counts the error response as contact with the
  follower, so the leader's quorum-loss step-down (check-quorum) never fires.
- The follower's polls carry the higher term, but the old leader's `LeaderRole.onPoll`
  (`roles/LeaderRole.java:560`) ignores that term. The follower's log is behind (it needs a
  snapshot), so it cannot win an election either.

**Scenario (3 nodes A, B, C).** A leads term t. B is behind A's compaction point, so it needs
a snapshot. C, which is up to date, campaigns in t+1, gets B's vote, then crashes. A and B can
talk to each other and form a majority, and A has the most recent log, yet:
- A stays leader of t and keeps sending snapshots that B rejects;
- B stays follower of t+1 and cannot be elected;
- nothing commits until C comes back.

**Proof.** Test `leaderStepsDownWhenAnInstallIsRejectedWithAHigherTerm`, 12 s of wall clock
with A and B connected without loss:

```
install-loop: heartbeats=9361 installs=9361 A=LEADER/t1 B=FOLLOWER/t2 failures(B)=0
```

**Why it matters.** A single node crash, timed after it has collected one vote, makes a 3-node
partition unavailable for as long as that node stays down. This is the same class of bug as the
earlier fix for Configure (2987196829a), which did not cover Install.

**Fix direction.** Return the follower's term in `InstallResponse` and step down on a higher
one. Or, without a protocol change: do not count an error response as contact, and/or step down
in `onPoll`/`onVote` when the request's term is higher.

---

## D2 — A follower acknowledges an entry it failed to flush

**Paper.** Figure 2, *Persistent state on all servers*: "Updated on stable storage before
responding to RPCs."

**Implementation.**
- When the flush of an append fails, the follower rejects the append.
- If that rejection is lost (request timeout), the leader's next empty append has `prevLogIndex`
  equal to the unflushed entry.
- The follower matches that entry in its log, skips the flush because the request has no
  entries (`roles/PassiveRole.java:1024`), and answers success.
- The leader then counts the follower in the quorum for an entry that is not on its disk.

**Proof.**
- Handler test `followerAcknowledgesOnlyFlushedEntries`:

  ```
  unflushed-ack: acked=3 flushed(B)=2 committed(A)=3
  ```

- End-to-end test `committedEntrySurvivesAPowerLossOfOneMember`. A commits entry 3 with B's
  acknowledgement. B then loses power, which drops what was not flushed, A becomes unreachable,
  and B and C elect a new leader.
  - Control (no flush failure): passes, entry 3 survives.
  - With the flush failure: C is elected in term 2, and index 3 holds a term-1 entry on A but a
    term-2 entry on C. The committed entry is overwritten.

**Faults needed.** A transient flush error, a lost or timed-out reply, a power loss of the same
follower, and loss of the leader.

**Fix direction.** Before acknowledging, check that the entries up to the acknowledged index are
flushed (or flush on empty appends when the last flushed index is lower than the matched index).

---

## D3 — Term and vote are not persisted atomically

**Paper.** Figure 2: `currentTerm` and `votedFor` are persistent state, updated on stable
storage before responding to RPCs. Moving to a new term resets `votedFor`.

**Implementation.**
- `RaftContext.setTerm` (`impl/RaftContext.java:1570`) writes the term with
  `meta.storeTerm(term)`, then clears the vote with `meta.clearVote()`. These are two separate
  DSYNC writes.
- A crash between the two leaves the new term on disk with the *previous term's* vote.
- `PassiveRole.handleVote` then grants a request from that candidate through its third branch
  (`roles/PassiveRole.java:578`, `hasVotedFor`), which skips the log up-to-date check.

**Proof.**
- Handler test `voteOfAnEarlierTermDoesNotSurviveACrashInTheNextTerm`: after such a crash, B
  grants its vote in the new term to C, whose log is shorter.

  ```
  stale-vote: VoteResponse{status=OK, term=2, voted=true}
  ```

- End-to-end test `electedLeaderHasAllCommittedEntries`, 5 nodes. N had voted for X in term t;
  in t the cluster commits index 4 without X. N then crashes between the term write and the vote
  clear of t+1, and X campaigns in t+1.
  - Control (vote cleared): X stays CANDIDATE.
  - With the crash image: N re-grants its stale vote, X is **elected without committed
    index 4**, and the cluster ends with commit index 3 everywhere.

  ```
  completeness crash=true: committed(A)=4 role(X)=LEADER/t3; end: X commit=3 N commit=3 last=3 O commit=3
  ```

**Faults needed.** A crash in the window between two fsyncs, plus a candidate from the previous
term whose request arrives after the restart. Small probability, but a violation of Leader
Completeness.

**Fix direction.** Persist term and vote in one write (one record in the meta file), and/or check
the log in the `hasVotedFor` branch too.

---

## D4 — Demoting several voters at once, then a crash, drops acknowledged entries

**Paper.** Figure 3, Leader Completeness / State Machine Safety, which §6 must preserve across
configuration changes.

**Implementation.**
- The commit index is only written to the meta file's buffer and reaches disk with the next
  flush of the last flushed index (`storage/system/MetaStore.java:261`).
- On start, a member whose type is PASSIVE truncates "uncommitted" entries down to that persisted
  commit index (`roles/PassiveRole.java:114`, `truncateUncommittedEntries`), deleting entries it
  had acknowledged.

**Proof.** Test `demotedVoterKeepsAcknowledgedEntriesOverACrash`: reconfigure {A, B, C} to A
ACTIVE, B and C PASSIVE, while C is unreachable. A and B commit the joint configuration and an
entry after it. Then B is killed.
- Control (no crash): consistent.
- With the crash: B goes from last index 5 to 2, B and C elect C in term 2 while A still leads
  term 1, and index 3 differs between A and C.

  ```
  demote end crash=true: A=LEADER/t1 commit=5, B=PASSIVE/t2 commit=3 last=3, C=LEADER/t2 commit=3 last=3
  ```

**Reach.** No production caller changes several voters in one request: only the local member is
demoted, one at a time. With a single demotion, the remaining voters still intersect every quorum
that acknowledged the entries, so this is latent. It becomes reachable as soon as a caller demotes
more than one voter per configuration change.

**Fix direction.** Do not truncate on start beyond what the role change requires, or persist the
commit index before acknowledging a configuration that demotes the member.

---

## D5 — A late duplicate of the first append of a term crashes the follower's role

**Paper.** §5.5: "Raft RPCs are idempotent, so this causes no harm"; messages may be duplicated
and delayed.

**Implementation.**
- When a follower has compacted its log, a delayed or duplicated copy of the leader's first
  append from the start of the log (`prevLogIndex` 0, `prevLogTerm` 0) makes it call
  `resetLog(1)`.
- `RaftLog.reset` refuses to delete committed entries and throws `IllegalStateException` (that
  guard keeps the data safe).
- The exception is not caught. In production, the uncaught-exception handler moves the member to
  INACTIVE.

**Proof.** Test `delayedAppendFromTheLogStartIsHarmless`:

```
duplicate-first-append: last 402->402 failure=Uncaught exception java.lang.IllegalStateException:
Expected to delete index after 1, but it is lower than the commit index 402.
```

**Reach.** The transport does not duplicate messages, so this needs a very late copy of the
request. It is an availability problem for one member, not a safety problem.

**Fix direction.** Treat an append whose entries are all already present (or below the commit
index) as a match instead of a reset.

---

## D6 — The leader does not step down on an Install request with a higher term

**Paper.** Figure 2, *All Servers*: a request with a higher term converts the receiver to
follower.

**Implementation.** `LeaderRole.onInstall` updates the term and the leader, but the role stays
LEADER.

**Proof.** Test `leaderStepsDownOnAnInstallRequestWithAHigherTerm`:

```
leader-install: LEADER term 1->2 leader=DefaultRaftMember{id=1, ...}
```

**Reach.** Latent: a new leader always sends Configure before any Install, and Configure demotes
the old leader. It becomes live if that ordering ever changes or the Configure is lost while the
Install arrives (each message type has its own connection).

---

## D7 — A candidate stays candidate when the leader of its term sends Install or Configure

**Paper.** §5.2: "If the leader's term … is at least as large as the candidate's current term,
then the candidate recognizes the leader as legitimate and returns to follower state."

**Implementation.**
- `InactiveRole.onConfigure` and `PassiveRole.onInstall` update term and leader for a candidate,
  but do not change its role.
- Only Append demotes a candidate (`roles/CandidateRole.java:281`).

**Proof.** Test `candidateStepsDownOnAnInstallRequestOfItsTerm`:

```
candidate-install: CANDIDATE leader=DefaultRaftMember{id=1, ...}
```

**Impact.** Liveness only. If the appends that follow are lost, the candidate can time out and
start another election against a working leader.

---

## D8 — Votes are not ignored while a leader is known to be live

**Paper.** §6: "if a server receives a RequestVote RPC within the minimum election timeout of
hearing from a current leader, it does not update its term or grant its vote."

**Implementation.** Neither the poll (pre-vote) nor the vote handler checks how recently the
member heard from the leader. A member whose log is up to date and that cannot reach the leader
gets the poll accepted and wins a vote in the next term.

**Proof.** Test `followerOfALiveLeaderIgnoresPollsAndVotes`, B had just received a heartbeat:

```
live-leader: poll accepted=true voted=true term 1->2
```

**Impact.** Liveness only and bounded: with one broken link in a 3-node cluster (each of the
three links tried, 10 simulated minutes each), there was at most one leader change, then the
cluster stayed stable (`singleBrokenLinkDoesNotChangeTheLeaderRepeatedly` passes).

---

## D9 — A stale InstallSnapshot aborts the current leader's snapshot transfer

**Paper.** Figure 13, receiver rule 1: "Reply immediately if term < currentTerm."

**Implementation.** `PassiveRole.onInstall` aborts the pending snapshot when the incoming chunk
belongs to a different snapshot (`roles/PassiveRole.java:175`). This happens *before* the term
check in `preProcessInstallRequest`, so a late chunk from an older leader destroys the transfer
of the current one.

**Proof.** Test `staleInstallDoesNotAbortTheSnapshotOfTheCurrentLeader`:

```
stale-install: events=[started, ended]   (expected: [started])
```

**Impact.** Liveness only: the current leader restarts the transfer.

**Fix direction.** Do the term check first.

---

## Differences that are safe

**D10 — Up-to-date check with a snapshot-only log (§5.4.1, §7).**
- `PassiveRole.isLogUpToDate` (`roles/PassiveRole.java:488`) grants any vote when the log is
  empty, even if the member holds a snapshot. Test `memberWithOnlyASnapshotDoesNotVoteForAnEmptyLog`:
  `snapshot=7 voted for lastLogIndex=1: true`.
- A candidate whose log is empty but holds a snapshot sends lastLogIndex/lastLogTerm (0, 0),
  not the snapshot's last included entry.
- The paper would compare against the snapshot's last included entry. The TLA+ model of the
  implementation, with this behaviour, found no safety violation: exhaustive at 3 servers,
  term ≤ 3, index ≤ 2, ≤ 7 messages (690,854 states), and partial at index ≤ 3, ≤ 9 messages
  (46M states). The reason: a member with only a snapshot holds only committed entries, and every
  quorum still intersects the quorum that committed them. Worth aligning with the paper anyway,
  as it removes a reason this is safe that depends on quorum arithmetic.

**D11 — Order of snapshot install (Fig. 13 rules 5–7).** The paper saves the snapshot, then
discards the log. Zeebe resets the log when the snapshot is received, then persists it. The TLA+
model includes a crash between the two (`CrashDuringInstall`) and finds no violation at the same
bounds, because the reset member restarts from its previous snapshot and only gives up entries a
quorum already holds.

## Not counted as deviations

- Force-configure: unsafe by design (operator recovery tool).
- `Delayed` and `Noop` flush strategies: configuration options that knowingly give up
  Figure 2's durability; the default `Direct` flush conforms (apart from D2).
- §8 client interaction (sessions, linearizable reads): not implemented at the Raft layer; all
  commands go through the log.
- Election timing (§5.2): with priority election (default) followers do not randomise timeouts;
  a decreasing target priority plays that role and candidates randomise. Different mechanism,
  same goal; no liveness problem was observed.

## How to reproduce

From the worktree `.worktree/raft-verification`:

```
./gradlew --console=plain -Pskip.fe.build :zeebe-atomix-cluster:test --tests RaftPaperConformanceTest
```

Expected: 20 tests, 12 failures (D1–D9 and the end-to-end tests for D2, D3, D4); the 8 that pass
are the controls and the bounded-disruption checks. Each test prints a `PROBE` line with the
observed state.

Limits: deterministic harness, not a real cluster. Disk loss is modelled with crash images, so
torn writes and corruption are out of scope. The likelihood statements for D2–D4 are arguments,
not measurements.
