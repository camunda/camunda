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
        Note left of S: ACKNOWLEDGED, FINISHED, COMPLETED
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
- **COMPLETED** means the partition also finished all work the command started there. A partition
  that does not defer is COMPLETED when it acknowledges. A feature may also defer with nothing
  pending and complete right away.
- On the source, `FINISHED` (exists) means every partition received, processed and acknowledged the
  command. The new `COMPLETED` means the command's effect is done on all partitions.
- Tracking belongs to command distribution, not to deletion or batch operations.
- Queues still advance on ACKNOWLEDGED, because a drain can take years and must not block
  deployments.

**D2. Two hooks, at most one per trigger.** A hook is a command the source writes once a milestone
is reached on every partition.

- `onAllAcknowledged(intent, value)`: written right after `FINISHED`. For commands whose effect is
  done once every partition processed them.
- `onAllCompleted(intent, value)`: written right after `COMPLETED` (D4). For deletion, for example,
  a command that writes `FULLY_DELETED`.
- A second hook for the same trigger throws; fan-out belongs in the hook command. Hooks are
  stored without the caller's metadata and are never sent to other partitions. Only when nothing is
  distributed are they written in the caller's processing step, inheriting its follow-up metadata.
- Each hook follows its event in the log: event first, then the hook command.
- A distribution without hooks and without deferring partitions writes what the current release
  writes, plus `COMPLETED` right after `FINISHED`.

**D3. A partition defers its completion where the work starts and completes it when the work
ends; command distribution keeps the deferral.**

- A command whose work outlives the processing of the distributed command itself (for example
  draining instances after a deletion) defers. A receiver calls `deferCompletion(command,
  referenceKey)` while processing the distributed command, before `acknowledgeCommand(command)`;
  it throws for a command that was not distributed. A simple ArchUnit rule checks this order
  within the same method. The source defers on
  the request builder, with `deferCompletion(referenceKey)` before `distribute(command)`.
- A receiver processes a redistributed command idempotently and defers only work that processing
  this command started. Deferring on a retry after an earlier plain ACK lets the distribution
  complete before that work.
- The reference key is the feature's identifier of the work, for example the
  `processDefinitionKey` for deletion; the same reference key for the same command means the same
  work. Deferring the same work again is a no-op; deferring other work for the same distribution
  throws.
- Each partition stores its deferrals. The ACK takes `completionDeferred` from that state, not
  from the caller, so a retried distribution is ACKed as deferred while the work is open.
- When the work ends, the feature calls `completeCommand(valueType, intent, referenceKey)` on
  either side, which completes every distribution waiting on that work, for example a re-delete of
  a still-draining definition. It writes one `COMPLETE_PARTITION` per waiting distribution in one
  processing step, so features keep that number small, for example by rejecting re-requests while
  the work is open. A receiver sends `COMPLETE_PARTITION` to the source: a distribution of its own,
  retried until acknowledged, carrying the original distribution key in `distributionKey`. The
  source processes its own `COMPLETE_PARTITION` directly, without distributing or acknowledging
  it.
- State, not a flag: a distribution can be retried and processed twice with different feature
  state, and ACKs can overtake each other while the source acts on the first. With a caller-chosen
  flag, a retry that ACKs plainly while work is open makes the source write `COMPLETED` early,
  silently. And the feature that finishes the work knows its entity, not the distribution key.

**D4. The source aggregates completion and runs the hooks.**

- The request builder gains `onAllAcknowledged(intent, value)` and `onAllCompleted(intent, value)`,
  next to `withKey` and `inQueue`; either hook is optional.
- On a deferred ACK the source writes `ACKNOWLEDGED`, whose applier also marks the partition
  pending, then `FINISH` as usual once every partition acknowledged.
- On `COMPLETE_PARTITION` it writes `PARTITION_COMPLETED`, which clears the partition.
- The source's own deferral makes it a pending partition too, so its share closes the same way,
  with its own `COMPLETE_PARTITION` and `PARTITION_COMPLETED`.
- `COMPLETED` is always written, with or without hooks, and has one owner at a time: `FINISH` writes
  it right after `FINISHED` if no completion is open; afterwards the `COMPLETE_PARTITION` that
  closes the last one writes it.
- A `COMPLETE_PARTITION` that arrives before the ACK acknowledges the partition. A duplicate
  `COMPLETE_PARTITION` is rejected but acknowledged, so the sender stops retrying.
- If nothing is distributed (one partition, or only the source's own partition), no distribution
  events are written; the hooks are written directly, the acknowledged one first. If the source
  deferred, it writes `STARTED`, `COMPLETION_DEFERRED` and `FINISH` instead, and `COMPLETED` waits
  for its completion. With receivers, too, `COMPLETION_DEFERRED` follows `STARTED` right away, so
  `COMPLETED` can never precede `STARTED`.

**D5. Protocol: one new command, four new events, three new event versions, four new column
families.**

- New command: `CommandDistribution:COMPLETE_PARTITION` (a partition's report). A hook command is
  defined by its feature, for example deletion's command that writes `FULLY_DELETED`.
- New events on the source:
  - `PARTITION_COMPLETED`: a pending partition reported its `COMPLETE_PARTITION`.
  - `COMPLETED`: the command's effect is done on all partitions; written for every distribution.
    The `onAllCompleted` hook follows, if registered.
- New events on the deferring partition, receiver or source:
  - `COMPLETION_DEFERRED`: the partition completes the distribution's work later. On the source it
    also marks the source pending.
  - `DEFERRAL_COMPLETED`: the partition completed it.
- New event versions: `STARTED` v2 stores the hooks; `ACKNOWLEDGED` v2 also marks the partition
  pending when the ACK carries `completionDeferred = true`; `FINISHED` v2 also removes the
  `ALL_ACKNOWLEDGED` hook.
- New state, all partition-local; the first two on the source:
  - `COMMAND_DISTRIBUTION_HOOKS`, keyed [distribution key | trigger], the distribution key a foreign
    key to the distribution record. `FINISHED` removes the `ALL_ACKNOWLEDGED` hook, `COMPLETED` the
    `ALL_COMPLETED` hook. Should a trigger ever need a list of hooks, it becomes a new field in the
    stored value of the same row, without a key change.
  - `COMMAND_DISTRIBUTION_PENDING_COMPLETION`, keyed [distribution key | partition], the
    distribution key a foreign key to the distribution record. A deferred `ACKNOWLEDGED`, or the
    source's own `COMPLETION_DEFERRED`, adds a row, `PARTITION_COMPLETED` removes it. Rows outlive
    the distribution record, which goes at `FINISHED`.
  - On the deferring partition, two column families for the same deferrals, written by
    `COMPLETION_DEFERRED` and removed by `DEFERRAL_COMPLETED`:
    `COMMAND_DISTRIBUTION_DEFERRED_BY_DEFERRAL_KEY`, keyed [deferral key | distribution key], for
    `completeCommand`'s prefix lookup; and `COMMAND_DISTRIBUTION_DEFERRED_BY_DISTRIBUTION_KEY`,
    keyed [distribution key] with the deferral key as value, for the ACK and the check against
    deferring other work.
  - The deferral key is one string, built only by the engine from the protocol numbers of value
    type and intent and the reference key, so renames are safe, and a later non-long reference key
    (for example tenant and `bpmnProcessId`) needs no state migration; the API takes a `long` for
    now.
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
  every distribution writes `STARTED` v2, `FINISHED` v2 and `COMPLETED`, and every ACK
  `ACKNOWLEDGED` v2, any distribution started on an upgraded leader does this. So does every
  deferral, through `COMPLETION_DEFERRED` and `DEFERRAL_COMPLETED`, on the source or a receiver.
- If leadership moves back to an old broker after new events were written, that partition stalls
  until the broker is upgraded.
- An old source ignores `completionDeferred` and counts a deferred ACK as done. This is harmless:
  nothing on an old broker waits for `COMPLETED`, since it has no hooks. Hooks and
  `completionDeferred` ship in the same release.
- A partition with an old receiver completes as today: at its ACK, or for deletion at its
  `DELETE_COMPLETE` (Addendum, Deletion).
- An old source skips `COMPLETE_PARTITION` and never acknowledges it, so the distribution retries
  until the source is upgraded, and `FULLY_DELETED` comes late.
- An old broker that installs a snapshot taken by a new one can lose an old receiver's report, a
  pending hook or a deferral.
- An old receiver that already drained, and whose only `DELETE_COMPLETE` partition 1 rejected
  before the tracked re-delete started, stays pending: nothing resends its report. 8.10 hangs the
  same way on its legacy pending set.

All cases but the last two end with the upgrade; those two are accepted limitations.

### Partition scaling

Per [docs/zeebe/dynamic_scaling.md](../../../docs/zeebe/dynamic_scaling.md), partitions can only be
added. A new partition starts from a snapshot of partition 1 that holds only global state, such as
deployments and routing; all distribution state is partition-local and stays behind.

- The receivers are fixed at `STARTED` (the desired partitions at that time). A partition added
  later never takes part, so `COMPLETED` covers only the partitions that existed at `STARTED`.
- A new partition has no partition-local state, so it starts without deferrals; the deferral
  column families are partition-local too. If an adopter's effect reaches it through the snapshot,
  the adopter makes it consistent at bootstrap, as deletion already does for `DRAINING` definitions.
- A distribution started during scaling targets the scaling partition. Sending is held until the
  partition is bootstrapped, so `FINISHED` and `COMPLETED` wait for the bootstrap.
- A new partition can get an effect twice, through the snapshot and through the retried command.
  Receivers are idempotent as today; while the new partition's deferral is open, command
  distribution ACKs a retried command as deferred, from its own state (D3).
- A distribution started on a partition other than 1, before that partition applied the scale-up,
  misses the new partition. This is true for every distribution today and not changed here.

## Consequences

- Deletion keeps `DRAINING`. Tracked deletions stop using `PENDING_PROCESS_DELETIONS_PER_PARTITION`
  and `DELETE_COMPLETE`. Both stay behind the adapter for old work, orphan recovery and replay.
- A deferring receiver's report is a single-partition distribution with its own `STARTED` to
  `COMPLETED`, like today's `DELETE_COMPLETE`, plus `PARTITION_COMPLETED` on the source. The
  source's own report stays local.
- Every distribution writes one more record, `COMPLETED`; a distribution with a hook also writes the
  hook.
- The new fields, `completionDeferred` and `referenceKey` among them, cost bytes on every
  distribution record.
- A deferral writes two more events, `COMPLETION_DEFERRED` and `DEFERRAL_COMPLETED`, and keeps two
  rows on the deferring partition until its own `completeCommand`.
- Pending-completion rows and the `ALL_COMPLETED` hook live until every partition completes, maybe
  years.

## Open questions

- Retention of finished distributions for status queries: engine with a TTL, or secondary storage
  only.
- Error visibility: the existing per-retry rejection, or the last error recorded on the
  distribution record.

## Accepted limitations in v1

- This ADR decides the mechanism. Process definition deletion is the intended first adopter; its
  adoption (Addendum, Deletion) is a later change. Batch operations and suspension keep their own
  aggregation until they are next changed.
- Out of scope: exposing completion through the API so clients can wait, and exporting or
  observing `COMPLETED`.
- Deletions started before the upgrade and orphan recovery stay on the legacy path. For them,
  scale-up behaves as today.
- The snapshot and already-drained rolling-update edges above.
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

How the first adopter is meant to use the mechanism; the details belong to the deletion change.

Today every partition reports its finished drain to partition 1 with `DELETE_COMPLETE`, and
partition 1 keeps a pending set per deletion. Deletions already on that path when the upgrade
happens, and orphan recovery (#64586), finish on it. Nothing is migrated.

- Deletions that a new broker starts are tracked. They start on partition 1, like today: the
  request goes to the partition encoded in the definition key, and definitions are deployed there.
  Deletions from before the upgrade and orphan recovery (#64586) stay on today's path.
- Every partition reports either way. New ones send `COMPLETE_PARTITION`; if its source does not
  track the deletion, an adapter turns it into `DELETE_COMPLETE`. Partition 1 counts a
  `DELETE_COMPLETE` first for a today's-path deletion waiting on that partition, otherwise for the
  tracked one.
- During a rolling update an old receiver only sends `DELETE_COMPLETE`, so for deletion its ACK
  does not count as done.
- Receivers defer with the `processDefinitionKey` as reference key and call `completeCommand` at
  drain end. A partition still draining from an earlier deletion defers a new one for the same
  work, so it ACKs "not done yet", and that one `completeCommand` completes both.
- A second deletion of the same definition is rejected while a tracked one is open. This guard, and
  an old receiver's `DELETE_COMPLETE`, look up a tracked deletion by definition key by scanning the
  open `ALL_COMPLETED` hooks.
- Deletion ACKs always carry `completionDeferred`, even when untracked, so the source can tell a
  new partition from an old one. With nothing to drain, a receiver defers, ACKs, then completes
  right away.
- Deletion's rejection of a definition that is still draining changes: today it ACKs plainly, now
  it ACKs "not done yet".
- Receivers always defer, since they cannot tell whether a distribution is tracked; the source
  decides. A tracked deletion adds no old-path pending entries.

### Protocol details

- `STARTED`, `ACKNOWLEDGED` and `FINISHED` are always written at their latest version, v2.
  `STARTED` v2 also stores the hooks; `ACKNOWLEDGED` v2 also stores the pending completion
  [distribution key | partition] when `completionDeferred` is set; `FINISHED` v2 also removes the
  `ALL_ACKNOWLEDGED` hook. An old broker that takes over cannot apply v2 and
  stops, instead of silently skipping a hook or a pending partition. A deferred ACK still writes
  `ACKNOWLEDGED`, so queues advance and `FINISHED` is written as today. No intent is removed and no
  released applier changes.
- New `CommandDistributionRecord` fields: `hooks` (`STARTED`; one list, each entry a trigger, an
  intent and a value; not exported), `completionDeferred` (ACK), `distributionKey`
  (`COMPLETE_PARTITION` and `PARTITION_COMPLETED`: the original distribution), and `referenceKey`
  (`COMPLETION_DEFERRED`, `DEFERRAL_COMPLETED`: the deferred work). Msgpack writes every declared
  field, so every distribution record grows by some bytes, with or without a hook or deferral.
- `COMPLETION_DEFERRED` and `DEFERRAL_COMPLETED` are keyed by the distribution key and written on
  the deferring partition only; they are never sent.
- `COMPLETE_PARTITION` carries the original distribution key, the reporting partition, value type
  and intent. It is distributed unordered with `forPartition`, as `DELETE_COMPLETE` already is.
  `completeCommand` writes `DEFERRAL_COMPLETED` and a local `COMPLETE_PARTITION` command; on a
  receiver that command distributes the report, on the source it writes `PARTITION_COMPLETED`, then
  `COMPLETED` if the distribution is finished and nothing else is open.
- `COMMAND_DISTRIBUTION` is a distributable value type, so `COMPLETE_PARTITION` is sent like any
  other distributed command.

### Failure handling

- ACK and report can arrive in either order, for example when the ACK is lost and the command is
  redelivered. A report that arrives first acknowledges the partition and completes it; the later
  ACK is rejected as `NOT_FOUND` and changes no state.
- A retried distribution that a partition processes again while its deferral is open is ACKed as
  deferred, since the ACK reads the stored deferral, whatever the feature decides this time.
- A duplicate `COMPLETE_PARTITION` is rejected but still acknowledged, so the sender stops retrying,
  and changes nothing.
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
- **Non-long reference keys in the API:** when a feature's work has no long key; the state already
  stores strings.

### Alternatives considered

- **Capability gate, version gate or operator flag:** repo policy already accepts new records
  during rolling updates.
- **Track pending partitions for every distribution:** state on every command, with no reader.
- **Deletion reports "done" on the ACK:** a redelivery rejected as a duplicate would report done
  too early.
- **ACK and `COMPLETE_PARTITION` in one queue:** the ACK is a one-shot message, not a distribution;
  queuing it would change every distribution.
- **Block the queue until COMPLETED:** deletion would block deployments.
- **Keep hand-rolling per feature:** suspension would be the third copy.
- **No receiver state; the feature passes `completionDeferred` to `acknowledgeCommand` or the
  builder, and keeps the distribution key itself:** correct only if every ACK path, retries
  included, decides right; a wrong one is a silent early `COMPLETED` (D3).
- **One deferral column family:** the ACK and `completeCommand` look up by different keys;
  dropping either index gives up retry safety or usability.
- **Reject a second distribution for the same work:** either wrong (a plain ACK) or stuck (no ACK).
- **A string key for the work built by the feature:** every feature would have to build it right;
  the engine builds it from protocol numbers and the reference key instead.
- **The source completes its own share locally, without a pending completion or
  `COMPLETE_PARTITION`:** deferral and completion can be far apart, and a second bookkeeping path
  would have to agree with the first; the source's share would also close without
  `PARTITION_COMPLETED`.
- **Deferring on the source outside the builder:** completing before `distribute()` would write
  `COMPLETED` before `STARTED`.

