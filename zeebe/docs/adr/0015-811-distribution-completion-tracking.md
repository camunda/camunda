# Track when distributed commands are acknowledged and completed on every partition

**DRI**: Stephan Epping

**Status**: Proposed (8.11)

**Purpose**: Defines two milestones for a distributed command, acknowledged and completed on all
partitions. The source, the partition that distributes the command, can register a hook: a
follow-up command that it writes once every partition reached a milestone. This replaces
per-feature "fully done" aggregation, starting with process definition deletion and extending to
process definition suspension and resumption.

**Audience**: Zeebe engineers working on command distribution, or on a feature whose distributed
command starts work that finishes later; and AI agents reasoning about cross-partition lifecycles.

## Context

Issue [camunda/camunda#23156](https://github.com/camunda/camunda/issues/23156) asks to know when a
request has been processed on all partitions. Today a partition's only milestone is
`CommandDistribution:ACKNOWLEDGE`; when all partitions acknowledged, the source writes `FINISHED`.
Some commands start work that ends much later. Process definition deletion marks the definition
`DRAINING` on every partition and deletes it when its last instance ends. Each partition then sends
`Process:DELETE_COMPLETE` to partition 1, which tracks them in
`PENDING_PROCESS_DELETIONS_PER_PARTITION` and writes `FULLY_DELETED` after the last one. The same
pattern recurs:

- **Batch operations.** The lead partition distributes the batch, each partition works through its
  share and reports `BatchOperation:COMPLETE_PARTITION` or `FAIL_PARTITION` back, and the lead
  partition counts the reports and writes `COMPLETED` once all partitions are done.
- **Suspending and resuming a process definition** (#65686). `SUSPEND` and `RESUME` are distributed
  to all partitions, and each partition then suspends or resumes its running instances, which can
  take a while. Users want to know when the definition is suspended everywhere, and a resume must
  not be overtaken by an older suspend that is still in progress. Built by hand, this would be the
  third copy.

Each copy solves retries, lost reports, idempotency and scaling again on its own.

Proposed flow for one partition. The source writes `FINISHED` once every partition acknowledged,
followed by the `onAllAcknowledged` hook, and `COMPLETED` once every partition is done, followed by
the `onAllCompleted` hook.

```mermaid
sequenceDiagram
    participant S as Source
    participant P as Partition
    S->>P: command
    alt done
        P-->>S: ACK (completionDeferred = false)
        Note left of S: FINISHED, COMPLETED
    else not done yet
        P-->>S: ACK (completionDeferred = true)
        Note left of S: FINISHED
        Note over P: work ends
        P->>S: COMPLETE
        S-->>P: ACK
        Note left of S: COMPLETED
    end
```

- **Done** (`completionDeferred = false`): the command needs no further work on that partition.
- **Not done yet** (`completionDeferred = true`): the command left work on that partition that ends
  later, for example running instances that must finish before the definition can be deleted.

## Decisions

**D1. Two milestones per partition.**

- **ACKNOWLEDGED** keeps today's meaning: the partition processed the command.
- **COMPLETED** means the partition also finished all work the command started there. Without
  such work, a partition is COMPLETED when it acknowledges.
- On the source, `FINISHED` (exists) means the command is distributed: every partition
  acknowledged. The new `COMPLETED` means the command's effect is done: every partition is
  COMPLETED.
- Tracking belongs to command distribution, not to deletion or batch operations.
- Queues still advance on ACKNOWLEDGED, because a drain can take years and must not block
  deployments.

**D2. Two hooks; only `onAllCompleted` is tracked.** A hook is a command the source writes once a
milestone is reached on every partition.

- `onAllAcknowledged`: once every partition acknowledged the command. For commands whose effect
  is immediate, such as suspend. The source writes it right after `FINISHED`, which it already
  writes today once the last ACK arrived; nothing more is tracked.
- `onAllCompleted`: once every partition is COMPLETED (D4). For deletion, for example, a command
  that writes `FULLY_DELETED`.
- Only `onAllCompleted` turns on tracking (D3, D4). Any hook makes the source write a new `STARTED`
  version (Addendum, Protocol details), which old brokers cannot replay during a rolling update.
- A distribution without hooks writes what the current release writes, plus `COMPLETED` right
  after `FINISHED` (D4). The one exception is deletion: its receivers always defer (Addendum,
  Deletion).

**D3. A partition can say "processed, done later" and report when its work ends.**

- A command whose work outlives the processing of the distributed command itself (for example
  draining instances after a deletion) calls `deferCompletion(command, key)`, and later
  `ackCompletion(valueType, key)`. The key names the work; for deletion, the definition key, and
  the work ends with the definition's last instance. Command distribution keeps the bookkeeping.
- The ACK says whether work is still open (`completionDeferred`).
- `ackCompletion` sends `COMPLETE` to the source with the existing single-partition distribution,
  so it is retried until acknowledged.
- The source's own share counts like any other partition.
- A redelivered command whose work is still open is ACKed "not done yet" again; once the work is
  done, it is ACKed as done without side effects.

**D4. The source aggregates completion and runs the hooks.**

- `withKey(k).inQueue(q).onAllAcknowledged(cmd).onAllCompleted(cmd).distribute(command)`; either
  hook is optional. Once every partition acknowledged, the source writes `FINISHED` and then the
  `onAllAcknowledged` command. Once every participant is COMPLETED, it writes `COMPLETED` and then
  the `onAllCompleted` command. If no partition deferred, for example because no instances ran
  anywhere, `COMPLETED` and the `onAllCompleted` command follow `FINISHED` directly.
- Every distribution ends with `COMPLETED`, with or without hooks, so exporters see one end event
  for all of them.
- Each receiver sets `completionDeferred` on its ACK (D3). `false`: the partition is COMPLETED at
  the ACK. `true`: the source waits for that partition's `COMPLETE`. An old receiver sends no field;
  its ACK counts as COMPLETED, as today, except for deletion, where an old receiver reports later
  with `DELETE_COMPLETE` (Addendum, Deletion).

**D5. Protocol: one new command, four new events, one new column family per side.**

- New command: `CommandDistribution:COMPLETE` (a partition's report). A hook command is defined by
  its feature, for example deletion's command that writes `FULLY_DELETED`.
- New events:
  - Receiver, `COMPLETION_DEFERRED`: written with the first deferred ACK of a distribution; a
    redelivery writes none. Stores the open work, so `ackCompletion` finds the distribution later.
  - Receiver, `COMPLETION_REPORTED`: written by `ackCompletion` together with `COMPLETE`. Clears
    the open work.
  - Source, `PARTITION_COMPLETED`: a partition is done, at a plain ACK or at its `COMPLETE`.
  - Source, `COMPLETED`: every partition is done; written for every distribution. The
    `onAllCompleted` hook follows, if registered.
- New state:
  - Receiver, open work: (value type, work key, distribution key). `ackCompletion(valueType, key)`
    reports to every distribution open for that work, so two distributions waiting on the same
    drain are both told. `deferCompletion` for an entry that already exists is a no-op, so a
    redelivered command is answered "not done yet" again.
  - Source, tracked distributions: the hooks and the partitions not yet COMPLETED; removed once
    all registered hooks are written. Deletion's two lookups by definition key (the re-delete
    guard, and an old receiver's `DELETE_COMPLETE`) scan the open entries and match the definition
    key in the stored `onAllCompleted` command: one per
    tracked deletion whose instances still run, and only on deletes of a definition partition 1
    no longer has, or on old receivers' reports during a rolling update.
- The new `STARTED` version and the new record fields are in the Addendum, "Protocol details".

Example, a deletion where only partition 2 still runs instances:

```mermaid
sequenceDiagram
    participant P1 as Partition 1 (source)
    participant P2 as Partition 2
    Note left of P1: no instances: done
    P1->>P2: DELETE
    Note over P2: instances running
    P2-->>P1: ACK (completionDeferred = true)
    Note left of P1: FINISHED
    Note over P2: last instance ends
    P2->>P1: COMPLETE
    P1-->>P2: ACK
    Note left of P1: COMPLETED, FULLY_DELETED
```

### Rolling updates

Per [docs/zeebe/rolling_updates.md](../../../docs/zeebe/rolling_updates.md), "Processing", new
records and event versions are added when a feature needs them. The worst case during an update:

- An old follower replays a new event or event version and is unhealthy until upgraded. Since
  every distribution writes `COMPLETED`, any distribution started on an upgraded leader does this.
- If leadership moves back to an old broker after new events were written, that partition stalls
  until the broker is upgraded.
- A partition with an old receiver completes as today: at its ACK, or for deletion at its
  `DELETE_COMPLETE` (Addendum, Deletion).
- An old source skips `COMPLETE` and never acknowledges it, so the distribution retries until the
  source is upgraded, and `FULLY_DELETED` comes late. The skip is accidental: `Intent.UNKNOWN` (255)
  lands on an empty slot of the `RecordProcessorMap` array. A test against stable/8.10 must pin it.
- An old broker that installs a snapshot taken by a new one can lose an old receiver's report or a
  pending hook.
- An old receiver that already drained, and whose only `DELETE_COMPLETE` partition 1 rejected
  before the tracked re-delete started, stays pending: nothing resends its report. Main hangs the
  same way on its legacy pending set today.

All cases but the last two end with the upgrade; those two are accepted limitations.

## Consequences

- Deletion keeps `DRAINING`. Tracked deletions stop using `PENDING_PROCESS_DELETIONS_PER_PARTITION`
  and `DELETE_COMPLETE`. Both stay behind the adapter for old work, orphan recovery and replay.
- A deferring partition's report is a single-partition distribution, the same cost as today's
  `DELETE_COMPLETE`, plus two receiver events (`COMPLETION_DEFERRED`, `COMPLETION_REPORTED`) and
  `PARTITION_COMPLETED` on the source.
- Every distribution writes one more record, `COMPLETED`; a distribution with a hook also writes the
  hook.
- Source state for a deferred distribution lives until every participant completes, maybe years.

## Open questions

- Naming: `deferCompletion`/`ackCompletion`, or `completeDistribution`. Retention of finished
  distributions for status queries: engine with a TTL, or secondary storage only.
- Error visibility: the existing per-retry rejection, or the last error recorded on the
  distribution record.

## Accepted limitations in v1

- Only process definition deletion adopts the mechanism. Batch operations and suspension keep
  their own aggregation until they are next changed.
- Deletions started before the upgrade and orphan recovery stay on the legacy path. For them,
  scale-up behaves as today.
- The snapshot and already-drained rolling-update edges above.
- The stable/8.10 test that pins the old source skipping `COMPLETE` is still to be written.
- Errors are visible only as per-retry rejections, which exporters do not index by default.
- No cancellation or supersession: a later command for the same key does not cancel an earlier
  command's open work.
- No operator API, metrics or status query for open completions.

## Source

- [Wait until request has been processed on all partitions (camunda/camunda#23156)](https://github.com/camunda/camunda/issues/23156)
- Process definition suspension distribution (camunda/camunda#65686)
- Receiver errors leave distributions pending (camunda/camunda#54132)
- Draining deletion: camunda/camunda#55930, #56975; orphan recovery #64586

## Addendum

### Deletion: today's path and the tracked path

Today every partition reports its finished drain to partition 1 with `DELETE_COMPLETE`, and
partition 1 keeps a pending set per deletion. Deletions already on that path when the upgrade
happens, and orphan recovery (#64586), finish on it. Nothing is migrated.

- Deletions that a new broker starts are tracked. They start on partition 1, like today: the
  request goes to the partition encoded in the definition key, and definitions are deployed there.
  Deletions from before the upgrade and orphan recovery (#64586) stay on today's path.
- Every partition reports either way. New ones send `COMPLETE`; if its source does not track the
  deletion, the adapter turns it into `DELETE_COMPLETE`. Partition 1 counts a `DELETE_COMPLETE`
  first for a today's-path deletion waiting on that partition, otherwise for the tracked one.
- During a rolling update an old receiver only sends `DELETE_COMPLETE`, so for deletion its ACK
  does not count as done.
- A partition still draining from an earlier deletion ACKs a new one as "not done yet", and
  counts as done once that drain reports.
- A second deletion of the same definition is rejected while a tracked one is open.
- Deletion ACKs always carry `completionDeferred`, even when untracked, so the source can tell a
  new partition from an old one.
- Deletion's rejection of a definition that is still draining changes: today it ACKs plainly, now
  it ACKs "not done yet".
- Receivers always defer, since they cannot tell whether a distribution is tracked; the source
  decides. A tracked source writes `DRAINING` with empty `drainPartitions`, so the unchanged applier
  adds no old-path entries. `COMPLETE` carries the `ProcessRecord` built at drain end (with
  `deleteHistory`), because the definition may already be gone. `completionKey` on `COMPLETE` names
  the original distribution. When the adapter turns an untracked `COMPLETE` into `DELETE_COMPLETE`,
  it reuses the `COMPLETE`'s record key, which was generated on the reporting partition, because
  partition 1 reads the reporter from that key.

### Protocol details

- `STARTED` v2, written instead of v1 only when a distribution has a hook: also stores the hooks
  and the participants, including the source's own deferral. An old broker that takes
  over cannot apply v2 and stops, instead of silently skipping the hook. A deferred ACK writes the
  usual `ACKNOWLEDGED`, so queues advance and `FINISHED` is written as today. No intent is removed
  and no existing applier changes.
- New `CommandDistributionRecord` fields: `hooks` (`STARTED`; one list, each entry a trigger and
  a command, so the second hook adds no field), `completionDeferred` (ACK), and `completionKey`
  plus `reportPayload` (`COMPLETE`: the original distribution and the feature's report). Msgpack
  writes every declared field, so every distribution record grows by a few bytes, with or without
  a hook. The hooks are not exported.
- `COMPLETE` is distributed unordered with `forPartition`, as `DELETE_COMPLETE` and batch
  operations already are, and carries the feature's report payload. On the source itself it is
  written locally, since distributing to the own partition is a no-op. The source's own deferral
  happens before `distribute` is called, so the builder picks it up. In a one-partition cluster
  nothing is distributed today, but a distribution with `onAllCompleted` is still tracked.
- To answer a redelivery "not done yet", a feature calls `deferCompletion` again, also on a
  rejection path; for an entry that already exists this is a no-op.
- `COMMAND_DISTRIBUTION` becomes a distributable value type, so `COMPLETE` is sent like any other
  distributed command.

### Failure handling

- ACK and report can arrive in either order, for example when the ACK is lost and the command is
  redelivered. A report that arrives first marks the partition COMPLETED; the later ACK changes
  nothing.
- The two hooks are not ordered: a `COMPLETE` that arrives before the last ACK can make
  `COMPLETED` and its hook come before `FINISHED`. The source keeps the tracking state until all
  registered hooks are written.
- A duplicate `COMPLETE` is still acknowledged, so the sender stops retrying, and changes nothing.
- A deletion redelivered after its partition reported (D3) is ACKed as done: it is rejected as
  not found, or, with `deleteHistory`, takes the history path (a no-op
  for distributed commands) and writes `DELETED`.
- An unexpected processing error is not acknowledged, so the source keeps retrying, as today. Each
  attempt writes a rejection keyed by the distribution key (`PROCESSING_ERROR`, or
  `EXCEEDED_BATCH_RECORD_SIZE` without a reason). It is exported, but exporters index rejections
  only if configured to (`index.rejection` is false by default).

### Future improvements

- **Remove the old deletion path:** once no 8.10 broker can join (8.12), wait out or migrate the
  remaining old-path deletions, then drop the adapter's processors; appliers stay for replay. Not
  done in 8.11, because old receivers keep creating old-path work during the rolling update, and the
  old state has no distribution keys to convert from.
- **Hooks as their own events:** register each hook with its own event next to `STARTED`, instead
  of carrying all hooks in `STARTED`, when many or large hooks push `STARTED` toward the max record
  size.
- **Supersession and a CANCELLED outcome:** when distributions cancel each other's work, for
  example a resume that must cancel a still-running suspend.
- **Post-completion markers:** when reprocessing a redelivered command after its work is done
  has side effects.
- **Single-shot `redistribute`, read-only query API, metrics:** when drains that end unnoticed occur
  in practice, or #23156 gets a user-facing status.
- **A dedicated failure event, rejection details and a FAILED outcome:** when a rejection per retry
  is too noisy, or a read model needs them.
- **Other adopters** (batch operations, suspension): when each is next changed.

### Alternatives considered

- **Capability gate, version gate or operator flag:** repo policy already accepts new records
  during rolling updates.
- **Track every distribution:** extra records on every command, with no reader.
- **Deletion reports "done" on the ACK:** a redelivery rejected as a duplicate would report done
  too early.
- **ACK and `COMPLETE` in one queue:** the ACK is a one-shot message, not a distribution; queuing it
  would change every distribution.
- **Block the queue until COMPLETED:** deletion would block deployments.
- **Keep hand-rolling per feature:** suspension would be the third copy.

