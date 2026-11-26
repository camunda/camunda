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

## Decisions

**D1. Two milestones per partition.**

- **ACKNOWLEDGED** keeps today's meaning: the partition processed the command.
- **COMPLETED** means the partition also finished all work the command started there. Without
  such work, a partition is COMPLETED when it acknowledges.
- Tracking belongs to command distribution, not to the feature, so retries and idempotency are
  solved once for every adopter.
- Queues still advance on ACKNOWLEDGED, because a drain can take years and must not block
  deployments.

**D2. Only distributions that register a completion hook are tracked.**

- **Hooks:** a hook is a command that the source partition writes once a milestone is reached on
  every partition. There is one per milestone:
  - `onAllAcknowledged`: written once every partition has processed the command. It fits commands
    whose effect is immediate, so "processed everywhere" already means "done everywhere".
    Example: once every partition processed a suspend, none of them accepts new instances of that
    definition, and the hook can report that. It is cheap: command distribution already notices
    when the last partition acknowledges (that is when it writes `FINISHED` today), so it only has
    to store the hook and write it at that moment. Today's closest tool,
    `afterQueue(q).continueWith(cmd)`, waits for a whole queue rather than one distribution.
  - `onAllCompleted`: written once every partition is COMPLETED (D4). For deletion it is
    `Process:FULLY_DELETE`.
- **Which hook tracks:** v1 builds both hooks, but only `onAllCompleted` makes a distribution
  tracked. `onAllAcknowledged` is stored with the distribution (`STARTED` v2, D8) and written when
  the source writes `FINISHED`; it adds no tracking state. Today only deletion registers
  `onAllCompleted`.
- **Why only those:** tracking costs extra records and new event versions, which brokers still on
  the old version cannot replay during a rolling update (see "Rolling updates"). That cost is only
  worth paying when something acts on completion.
- **Everything else is unchanged:** a distribution without any hook, such as a deployment or any
  other distributed command today, writes exactly the records the current release writes. No new
  fields, intents or event versions.
- **Single-partition clusters:** a deletion is still tracked, because it registers the hook even
  though there is no other partition to distribute to.

**D3. Receivers defer completion and report it later.**

- A processor that starts further work calls `deferCompletion(command, completionKey)`, and later
  `ackCompletion(valueType, completionKey)`. Deletion uses value type `RESOURCE_DELETION` and the
  process definition key. The framework stores `[valueType | completionKey] → distributionKey`,
  plus the reverse index `[distributionKey] → deferral` to detect redeliveries. The domain stores
  nothing.
- A receiver needs no hint from the source: it defers whenever the domain says so. The ACK carries a
  new field, `completionDeferred`, computed from the framework's deferral state, so a redelivery
  that the domain rejects as a duplicate still gets the right answer. For value types with a legacy
  adapter (D5), the receiver also writes `completionDeferred = false` explicitly, even when the
  distribution is untracked, because the source must tell a new receiver from an old one. ACKs of
  all other value types stay byte-identical to the current release.
- `ackCompletion` puts `COMPLETE` in an outbox, with the feature's report payload for the legacy
  fallback (D5), resent until the source acknowledges it.
- The source processes the command locally first and distributes it in the same step, as today. It
  defers its own share only on a tracked distribution, and is a participant only then; its
  `COMPLETE` is written locally.
- The source keeps its own index, `[valueType | completionKey] → distributionKey`, until the
  distribution is COMPLETED. The source's own deferral is gone once its share drains, but the
  in-progress guard and the routing of legacy reports (D5) still need to find the distribution.

**D4. The source aggregates completion and runs the hooks.**

- `withKey(k).inQueue(q).onAllAcknowledged(cmd).onAllCompleted(cmd).distribute(command)`; either
  hook is optional. Once every partition acknowledged, the source writes `FINISHED` and then the
  `onAllAcknowledged` command. Once every participant is COMPLETED, it writes `COMPLETED` and then
  the `onAllCompleted` command. Deletion's `onAllCompleted` hook is `Process:FULLY_DELETE`.
- `completionDeferred = false` means COMPLETED at the ACK; `true` means wait for the report. An ACK
  without the field comes from an old receiver and by default counts as COMPLETED, as today.
- Per-partition state only moves forward. A report (`COMPLETE`, or a legacy one such as
  `DELETE_COMPLETE`) that arrives before the ACK counts as both; a later ACK never moves it back.
- `COMPLETE` is idempotent. If the source has no state for the distribution key, it answers
  `NOT_TRACKED`: never started tracked here, or already finished.

**D5. Legacy work goes through a per-feature adapter.** Receivers always defer, as they cannot tell
whether a distribution is tracked; the source defers only on a tracked one. The adapter,
registered for `RESOURCE_DELETION`, owns the old processors and column families. Nothing is
migrated, and no old column family is reused for new work.

- Only a deletion sourced on partition 1 that starts a drain there is tracked, with the
  `FULLY_DELETE` hook. Its source writes `DRAINING` with empty `drainPartitions`, so the unchanged
  applier seeds no legacy entries. The receiver path, including partition 1 as a receiver, always
  fills `drainPartitions`. Everything else stays legacy and untracked: deletions
  started before the upgrade, deletions that land on another partition (D6), and the #64586
  orphan-recovery redistribution. Tracked, its "in progress" ACKs would count as COMPLETED and
  delete history early.
- `ackCompletion` without a deferral (a receiver's old drain, or the source's own drain on the
  legacy path), or a `COMPLETE` answered with `NOT_TRACKED`, means the drain is on the old path.
  The adapter sends `DELETE_COMPLETE` to partition 1, as today; a duplicate is rejected there.
  Because the definition may already be gone locally, `ackCompletion` takes the feature's report
  payload (for deletion, the `ProcessRecord` built at drain end, with `deleteHistory`) and the
  outbox keeps it; on `NOT_TRACKED` the adapter builds `DELETE_COMPLETE` from it.
- Partition 1 applies a `DELETE_COMPLETE` to the legacy pending set if it has an entry for that
  partition, otherwise to the open tracked distribution, which it finds through the source's
  index (D3).
- For deletion, an ACK without `completionDeferred` keeps the partition pending: an old receiver
  always reports its drain with `DELETE_COMPLETE`, and completing at the ACK would fully delete
  (and delete history) while that partition still runs instances.
- A receiver that rejects a distributed deletion because the definition is still draining locally,
  for example from an earlier untracked deletion, ACKs with `completionDeferred = true`. Its
  eventual `DELETE_COMPLETE` completes it. Acknowledging it as COMPLETED would let a tracked
  re-delete fully delete, and delete history, while that partition still runs instances. A
  definition already gone locally is acknowledged as COMPLETED.
- A deletion on partition 1 for a definition gone locally, while the index has an open
  distribution for it, is rejected as in progress, plain or with `deleteHistory`. Otherwise history
  could be deleted while instances still run elsewhere. Today, with legacy pending entries, only
  `deleteHistory` and distributed requests are rejected; a plain re-delete is redistributed.

**D6. Gateways route deletions to partition 1.** Old receivers send `DELETE_COMPLETE` to partition
1, and a new partition after scale-up copies global state from partition 1, so only a deletion
sourced there gets every report and is either in that copy or delivered to it. Requests are routed
round-robin today; `BrokerDeleteResourceRequest` sets `DEPLOYMENT_PARTITION`, as deployments do.
This is internal routing, not an API change; it also moves DRG, form and resource deletions to
partition 1, which is harmless. A deletion that an old gateway sends to another
partition runs on the legacy path (D5): partition 1, as a receiver, fills the legacy set, and new
receivers get `NOT_TRACKED` and fall back to `DELETE_COMPLETE`. Until old gateways are gone,
scale-up behaves as today. Participants are fixed at start; completion checks membership, and
reports from non-participants are ignored. All new column families are partition-local.

**D7. Every step survives loss, duplication, reordering and failover.**

- All state changes are events with appliers, so nothing is lost on replay or leader change.
- While a deferral or outbox entry exists, a redelivered command is acknowledged with
  `completionDeferred = true` without processing. A redelivery after the source confirmed the
  report is processed again and ACKed: deletion rejects it as not found, or, with `deleteHistory`,
  takes the history path (a no-op for distributed commands) and writes `DELETED`.
- An unexpected processing error is not acknowledged, so the source keeps retrying, as today. Each
  attempt writes a rejection keyed by the distribution key (`PROCESSING_ERROR`, or
  `EXCEEDED_BATCH_RECORD_SIZE` without a reason). It is exported, but exporters index rejections
  only if configured to (`index.rejection` is false by default).
- Operators cannot change the mechanism: there is no API to cancel, complete or resend.

**D8. Protocol.**

- Commands: `CommandDistribution:COMPLETE`, `COMPLETE_ACKNOWLEDGE` (carries `completionTracked`,
  false for `NOT_TRACKED`), and `Process:FULLY_DELETE` with its processor. Receiver events:
  `COMPLETION_DEFERRED`, `COMPLETION_REPORTED`, `COMPLETION_CONFIRMED`. Source events:
  `PARTITION_COMPLETED`, `COMPLETED`. `STARTED` and `ACKNOWLEDGED` get new applier versions for
  tracked distributions: `STARTED` v2 stores the tracked completion and the source's own pending
  share, and `ACKNOWLEDGED` v2 records a participant as pending when its ACK says deferred.
  A distribution with only `onAllAcknowledged` also writes `STARTED` v2, so an old broker that
  takes over stops on it instead of finishing the distribution without writing the hook.
  Distributions without any hook keep writing v1. No intent is removed or deprecated and no
  applier is modified.
- Six new column families, all partition-local: the receiver's deferral, its reverse index and its
  outbox, and the source's tracked completion, pending participants and index (D3).
- New `CommandDistributionRecord` properties (`completionDeferred`, `completionKey`, both hooks,
  `completionTracked`, and `reportPayload` on `COMPLETION_REPORTED`, never sent to another
  partition) are omitted while unset. `completionTracked` defaults to false, so the source writes
  it explicitly. Today every declared property is written even at its default, and `STARTED`
  carries the full command, so this keeps every untracked record byte-identical. The one exception
  is the `ACKNOWLEDGE` command of a value type with a legacy adapter (D3); the source's events for
  it stay v1. There is no metadata or transport mark. The maximum command size never shrinks.
- Exporter templates and golden files change; the protocol owners must approve. `reportPayload`
  is exported with `COMPLETION_REPORTED`, so the templates map it as `enabled: false`, like
  `commandValue`. The Elasticsearch and OpenSearch `PREVIOUS_VERSION_MAPPER` must ignore the new
  getters, like `BusinessIdMixin`.

### Rolling updates

Per [docs/zeebe/rolling_updates.md](../../../docs/zeebe/rolling_updates.md), "Processing", new
records and event versions are added when a feature needs them. There is no capability gate,
version gate or operator flag. The worst case during an update:

- An old follower replays a new event or event version and is unhealthy until upgraded.
- If leadership moves back to an old broker after new events were written, that partition stalls
  until the broker is upgraded.
- A partition with an old receiver completes as today: at its ACK, or for deletion at its
  `DELETE_COMPLETE` (D5).
- An old source skips `COMPLETE`, so the receiver resends it until the source is upgraded, and
  `FULLY_DELETED` comes late. The skip is accidental: `Intent.UNKNOWN` (255) lands on an empty slot
  of the `RecordProcessorMap` array. A test against stable/8.10 must pin it.
- An old broker that installs a snapshot taken by a new one can lose an old receiver's report.
- An old receiver that already drained, and whose only `DELETE_COMPLETE` partition 1 rejected
  before the tracked re-delete started, stays pending: nothing resends its report. Main hangs the
  same way on its legacy pending set today.

This is acceptable: every other case is transient and ends with the upgrade. The snapshot case and the
already-drained old receiver are rare edges we accept; the latter needs a re-delete racing a
lagging partition 1 during the update.

### Future improvements (each built when its trigger occurs)

- **Supersession by a larger key, CANCELLED outcome, per-(source, queue) highest-processed key:**
  when an adopter's distributions cancel each other's work, such as suspend and resume.
- **Post-completion markers and their retention:** when an adopter cannot safely reprocess a
  redelivery after its report was confirmed.
- **Single-shot `redistribute` and a public query API:** when drains that end unnoticed (last
  instance banned) occur in practice.
- **`writesStateSharedByAllPartitions()` assertion:** when a second feature writes shared state.
- **A dedicated failure event:** when a rejection per retry is too noisy.
- **Rejection details and outcomes on ACK and `COMPLETE`, and a FAILED outcome:** when a read model
  or batch operations need them.
- **Metrics and gauges** (open deferrals, age, waits on scaling): when a second adopter lands or
  operations ask; deletion needs none for correctness.
- **Operator read API (read-only) and the export location of per-partition state:** when #23156
  gets a user-facing status.
- **Other adopters** (batch operations, suspension): when each is next changed.

## Alternatives considered

- **Capability gate, version gate or operator flag.** Repo policy accepts new records during
  rolling updates; a gate needs gossip changes and a latch, and version checks fail on pre-releases.
- **A "tracked" mark in record metadata or the inter-partition message.** Receivers always report
  and the source decides, so nobody needs it; it would grow every header.
- **Track every distribution.** It adds records to every command and widens rolling-update exposure
  without a reader.
- **`DRAINING` v2 for new deletions.** Empty `drainPartitions` with the existing applier is enough.
- **Deferral kept in the domain's state.** Every adopter would need its own state.
- **The domain reports "done" on the ACK.** A redelivery rejected as a duplicate would lie.
- **Block the queue until COMPLETED.** Deletion would block deployments.
- **Migrate legacy work.** The adapter is enough and needs no migration commands.
- **Keep hand-rolling per feature.** Suspension would be the third copy.

## Consequences

- Deletion keeps `DRAINING`. Tracked deletions stop using `PENDING_PROCESS_DELETIONS_PER_PARTITION`
  and `DELETE_COMPLETE`. Both stay behind the adapter for old work, old-gateway deletions, orphan
  recovery and replay.
- A tracked distribution writes `COMPLETED`; a deferring partition adds about six records.
- Source state for a deferred distribution lives until every participant completes, maybe years.

## Open questions

- Naming: `deferCompletion`/`ackCompletion`, or `completeDistribution`. Retention of finished
  distributions for status queries: engine with a TTL, or secondary storage only.
- Error visibility: the existing per-retry rejection, or the last error recorded on the
  distribution record, as asked for earlier.

## Accepted limitations in v1

- Only process definition deletion adopts the mechanism. Batch operations and suspension keep
  their own aggregation until they are next changed.
- Deletions started before the upgrade, deletions that an old gateway sends to another partition,
  and orphan recovery stay on the legacy path. For them, scale-up behaves as today.
- Rolling-update edges: an old broker that installs a new broker's snapshot can lose an old
  receiver's report, and an already-drained old receiver whose report was rejected before a
  tracked re-delete stays pending forever, as on main.
- An old source skips `COMPLETE` only by accident (the `Intent.UNKNOWN` slot); the test against
  stable/8.10 that pins it is still to be written.
- Errors are visible only as per-retry rejections, which exporters do not index by default.
- No cancellation or supersession: a later command for the same key does not cancel an earlier
  command's open work.
- No operator API, metrics or status query for open completions.
- `RESOURCE_DELETION` ACK commands carry `completionDeferred` even when untracked, so they are not
  byte-identical to the current release.

## Source

- [Wait until request has been processed on all partitions (camunda/camunda#23156)](https://github.com/camunda/camunda/issues/23156)
- Process definition suspension distribution (camunda/camunda#65686)
- Receiver errors leave distributions pending (camunda/camunda#54132)
- Draining deletion: camunda/camunda#55930, #56975; orphan recovery #64586

