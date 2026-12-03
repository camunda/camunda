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

Flow for one partition. The source writes `FINISHED` once every partition acknowledged, followed by
the `onAllAcknowledged` hook, and `COMPLETED` once every partition is done, followed by the
`onAllCompleted` hook.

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
        Note left of S: ACKNOWLEDGED (pending), FINISHED
        Note over P: work ends
        P->>S: COMPLETE_PARTITION
        S-->>P: ACK
        Note left of S: PARTITION_COMPLETED, COMPLETED
    end
```

- **Done** (`completionDeferred = false`): the command needs no further work on that partition.
- **Not done yet** (`completionDeferred = true`): the command left work on that partition that ends
  later, for example running instances that must finish before the definition can be deleted.

## Decisions

**D1. Two milestones per partition.**

- **ACKNOWLEDGED** keeps today's meaning: the partition received and processed the command.
- **COMPLETED** means the partition also finished all work the command started there. Without
  such work, a partition is COMPLETED when it acknowledges.
- On the source, `FINISHED` (exists) means every partition received, processed and acknowledged the
  command. The new `COMPLETED` means the command's effect is done on all partitions.
- Tracking belongs to command distribution, not to deletion or batch operations.
- Queues still advance on ACKNOWLEDGED, because a drain can take years and must not block
  deployments.

**D2. Two hooks, at most one per trigger.** A hook is a command the source writes once a milestone
is reached on every partition.

- `onAllAcknowledged(intent, value)`: written right after `FINISHED`. For commands whose effect is
  immediate, such as suspend.
- `onAllCompleted(intent, value)`: written right after `COMPLETED` (D4). For deletion, for example,
  a command that writes `FULLY_DELETED`.
- A second hook for the same trigger throws; fan-out belongs in the hook command. Hooks carry no
  metadata and are never sent to other partitions.
- Each hook follows its event in the log: event first, then the hook command.
- A distribution without hooks and without deferring partitions writes what the current release
  writes, plus `COMPLETED` right after `FINISHED`.

**D3. A partition can say "processed, done later" and report when its work ends.**

- A command whose work outlives the processing of the distributed command itself (for example
  draining instances after a deletion) sets `completionDeferred = true` on its normal `ACKNOWLEDGE`.
- When the work ends, the partition sends `COMPLETE_PARTITION` to the source: a distribution of its own,
  retried until acknowledged, carrying the original distribution key in `distributionKey`.
- The source's own share counts like any other partition.
- The receiver-side API for processors to defer and report, and the source's own deferral, are the
  next step (Open questions).

**D4. The source aggregates completion and runs the hooks.**

- The request builder gains `onAllAcknowledged(intent, value)` and `onAllCompleted(intent, value)`,
  next to `withKey` and `inQueue`; either hook is optional.
- On a deferred ACK the source writes `ACKNOWLEDGED`, whose applier also marks the partition
  pending, then `FINISH` as usual once every partition acknowledged.
- On `COMPLETE_PARTITION` it writes `PARTITION_COMPLETED`, which clears the partition.
- `COMPLETED` is always written, with or without hooks, and has one owner at a time: `FINISH` writes
  it right after `FINISHED` if no partition is pending; afterwards the `COMPLETE_PARTITION` that clears the
  last pending partition writes it.
- A `COMPLETE_PARTITION` that arrives before the ACK acknowledges the partition. A duplicate `COMPLETE_PARTITION` is
  rejected but acknowledged, so the sender stops retrying.
- If nothing is distributed (one partition, or only the source's own partition), no distribution
  events are written; the hooks are written directly, the acknowledged one first.

**D5. Protocol: one new command, two new events, two new event versions, two new column families
on the source.**

- New command: `CommandDistribution:COMPLETE_PARTITION` (a partition's report). A hook command is defined by
  its feature, for example deletion's command that writes `FULLY_DELETED`.
- New events, all on the source:
  - `PARTITION_COMPLETED`: a pending partition reported its `COMPLETE_PARTITION`.
  - `COMPLETED`: the command's effect is done on all partitions; written for every distribution.
    The `onAllCompleted` hook follows, if registered.
- New event versions: `STARTED` v2 stores the hooks; `ACKNOWLEDGED` v2 also marks the partition
  pending when the ACK carries `completionDeferred = true`.
- New state:
  - `COMMAND_DISTRIBUTION_HOOKS`, keyed [distribution key | trigger], the distribution key a foreign
    key to the distribution record. `FINISHED` removes the `ALL_ACKNOWLEDGED` hook, `COMPLETED` the
    `ALL_COMPLETED` hook. Should a trigger ever need a list of hooks, it becomes a new field in the
    stored value of the same row, without a key change.
  - `COMMAND_DISTRIBUTION_PENDING_COMPLETION`, keyed [distribution key | partition], the distribution
    key a foreign key to the distribution record. A deferred `ACKNOWLEDGED` adds a row,
    `PARTITION_COMPLETED` removes it. Rows outlive the distribution record, which goes at
    `FINISHED`.
- The new record fields are in the Addendum, "Protocol details".

Example, a deletion where only partition 2 still runs instances:

```mermaid
sequenceDiagram
    participant P1 as Partition 1 (source)
    participant P2 as Partition 2
    Note left of P1: no instances: done
    P1->>P2: DELETE
    Note over P2: instances running
    P2-->>P1: ACK (completionDeferred = true)
    Note left of P1: ACKNOWLEDGED (pending), FINISHED
    Note over P2: last instance ends
    P2->>P1: COMPLETE_PARTITION
    P1-->>P2: ACK
    Note left of P1: PARTITION_COMPLETED, COMPLETED, FULLY_DELETED
```

### Rolling updates

Per [docs/zeebe/rolling_updates.md](../../../docs/zeebe/rolling_updates.md), "Processing", new
records and event versions are added when a feature needs them. The worst case during an update:

- An old follower replays a new event or event version and is unhealthy until upgraded. Since
  every distribution writes `COMPLETED` and every ACK `ACKNOWLEDGED` v2, any distribution started
  on an upgraded leader does this.
- If leadership moves back to an old broker after new events were written, that partition stalls
  until the broker is upgraded.
- An old source ignores `completionDeferred` and counts a deferred ACK as done. This is harmless:
  nothing on an old broker waits for `COMPLETED`, since it has no hooks. Hooks and
  `completionDeferred` ship in the same release.
- A partition with an old receiver completes as today: at its ACK, or for deletion at its
  `DELETE_COMPLETE` (Addendum, Deletion).
- An old source skips `COMPLETE_PARTITION` and never acknowledges it, so the distribution retries until the
  source is upgraded, and `FULLY_DELETED` comes late. The skip is accidental: `Intent.UNKNOWN` (255)
  lands on an empty slot of the `RecordProcessorMap` array. A test against stable/8.10 must pin it.
- An old broker that installs a snapshot taken by a new one can lose an old receiver's report or a
  pending hook.
- An old receiver that already drained, and whose only `DELETE_COMPLETE` partition 1 rejected
  before the tracked re-delete started, stays pending: nothing resends its report. Main hangs the
  same way on its legacy pending set today.

All cases but the last two end with the upgrade; those two are accepted limitations.

### Partition scaling

Per [docs/zeebe/dynamic_scaling.md](../../../docs/zeebe/dynamic_scaling.md), partitions can only be
added. A new partition starts from a snapshot of partition 1 that holds only global state, such as
deployments and routing; all distribution state is partition-local and stays behind.

- The receivers are fixed at `STARTED` (the desired partitions at that time). A partition added
  later never takes part, so `COMPLETED` covers only the partitions that existed at `STARTED`.
- A new partition has no partition-local state, so it has no deferred work for a distribution it
  missed. If an adopter's effect reaches it through the snapshot, the adopter makes it consistent
  at bootstrap, as deletion already does for `DRAINING` definitions.
- A distribution started during scaling targets the scaling partition. Sending is held until the
  partition is bootstrapped, so `FINISHED` and `COMPLETED` wait for the bootstrap.
- A new partition can get an effect twice, through the snapshot and through the retried command.
  Receivers are idempotent as today; on a retried command they take `completionDeferred` from their
  own state.
- A distribution started on a partition other than 1, before that partition applied the scale-up,
  misses the new partition. This is true for every distribution today and not changed here.

## Consequences

- Deletion keeps `DRAINING`. Tracked deletions stop using `PENDING_PROCESS_DELETIONS_PER_PARTITION`
  and `DELETE_COMPLETE`. Both stay behind the adapter for old work, orphan recovery and replay.
- A deferring partition's report is a single-partition distribution, the same cost as today's
  `DELETE_COMPLETE`, plus `PARTITION_COMPLETED` on the source.
- Every distribution writes one more record, `COMPLETED`; a distribution with a hook also writes the
  hook.
- The new fields, `completionDeferred` among them, cost a few bytes on every distribution record.
- Pending-completion rows and the `ALL_COMPLETED` hook live until every partition completes, maybe
  years.

## Open questions

- Receiver side: does the receiver keep its own state of open work, or does the adopting feature
  keep the distribution key in its own state and send `COMPLETE_PARTITION` when its work is done? Leaning to
  the latter.
- Naming of the receiver API: `deferCompletion`/`ackCompletion`, or `completeDistribution`.
- Retention of finished distributions for status queries: engine with a TTL, or secondary storage
  only.
- Error visibility: the existing per-retry rejection, or the last error recorded on the
  distribution record.

## Accepted limitations in v1

- Out of scope for this package: exposing completion through the API so clients can wait, the first
  adopter (deletion), and exporting or observing `COMPLETED`.
- Only process definition deletion adopts the mechanism. Batch operations and suspension keep
  their own aggregation until they are next changed.
- Deletions started before the upgrade and orphan recovery stay on the legacy path. For them,
  scale-up behaves as today.
- The snapshot and already-drained rolling-update edges above.
- The stable/8.10 test that pins the old source skipping `COMPLETE_PARTITION` is still to be written.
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
- Every partition reports either way. New ones send `COMPLETE_PARTITION`; if its source does not track the
  deletion, the adapter turns it into `DELETE_COMPLETE`. Partition 1 counts a `DELETE_COMPLETE`
  first for a today's-path deletion waiting on that partition, otherwise for the tracked one.
- During a rolling update an old receiver only sends `DELETE_COMPLETE`, so for deletion its ACK
  does not count as done.
- A partition still draining from an earlier deletion ACKs a new one as "not done yet", and
  counts as done once that drain reports.
- A second deletion of the same definition is rejected while a tracked one is open. This guard, and
  an old receiver's `DELETE_COMPLETE`, look up a tracked deletion by definition key by scanning the
  open `ALL_COMPLETED` hooks.
- Deletion ACKs always carry `completionDeferred`, even when untracked, so the source can tell a
  new partition from an old one.
- Deletion's rejection of a definition that is still draining changes: today it ACKs plainly, now
  it ACKs "not done yet".
- Receivers always defer, since they cannot tell whether a distribution is tracked; the source
  decides. A tracked source writes `DRAINING` with empty `drainPartitions`, so the unchanged applier
  adds no old-path entries. The report needs the `ProcessRecord` built at drain end (with
  `deleteHistory`), because the definition may already be gone. When the adapter turns an
  untracked `COMPLETE_PARTITION` into `DELETE_COMPLETE`, it reuses the `COMPLETE_PARTITION`'s record key, which was
  generated on the reporting partition, because partition 1 reads the reporter from that key.

### Protocol details

- `STARTED` and `ACKNOWLEDGED` are always written at their latest version, v2. `STARTED` v2 also
  stores the hooks; `ACKNOWLEDGED` v2 also stores the pending completion [distribution key |
  partition] when `completionDeferred` is set. An old broker that takes over cannot apply v2 and
  stops, instead of silently skipping a hook or a pending partition. A deferred ACK still writes
  `ACKNOWLEDGED`, so queues advance and `FINISHED` is written as today. No intent is removed and no
  released applier changes.
- New `CommandDistributionRecord` fields: `hooks` (`STARTED`; one list, each entry a trigger, an
  intent and a value; not exported), `completionDeferred` (ACK), and `distributionKey` (`COMPLETE_PARTITION`: the
  original distribution). Msgpack writes every declared field, so every distribution record grows
  by a few bytes, with or without a hook.
- `COMPLETE_PARTITION` is distributed unordered with `forPartition`, as `DELETE_COMPLETE` and batch
  operations already are. On the source itself it is written locally, since distributing to the
  own partition is a no-op.
- `COMMAND_DISTRIBUTION` becomes a distributable value type, so `COMPLETE_PARTITION` is sent like any other
  distributed command.

### Failure handling

- ACK and report can arrive in either order, for example when the ACK is lost and the command is
  redelivered. A report that arrives first acknowledges the partition and completes it; the later
  ACK changes nothing.
- A duplicate `COMPLETE_PARTITION` is rejected but still acknowledged, so the sender stops retrying, and
  changes nothing.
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
- **Track pending partitions for every distribution:** state on every command, with no reader.
- **Deletion reports "done" on the ACK:** a redelivery rejected as a duplicate would report done
  too early.
- **ACK and `COMPLETE_PARTITION` in one queue:** the ACK is a one-shot message, not a distribution; queuing it
  would change every distribution.
- **Block the queue until COMPLETED:** deletion would block deployments.
- **Keep hand-rolling per feature:** suspension would be the third copy.

