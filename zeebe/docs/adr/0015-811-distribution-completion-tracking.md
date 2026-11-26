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

**D2. Two hooks; only `onAllCompleted` is tracked.** A hook is a command the source writes once a
milestone is reached on every partition.

- `onAllAcknowledged`: once every partition processed the command. For commands whose effect is
  immediate, such as suspend. Needs no tracking: it is written when the source writes `FINISHED`.
- `onAllCompleted`: once every partition is COMPLETED (D4). For deletion, `Process:FULLY_DELETE`.
- Only `onAllCompleted` turns on tracking (D3–D5). Tracking adds records and event versions that
  old brokers cannot replay during a rolling update, so only distributions that need it pay.
- A distribution without hooks writes exactly what the current release writes.

**D3. A partition can say "processed, done later" and report when its work ends.**

- Some commands start work that outlives their processing. For deletion, each partition must wait
  until the definition's last running instance ends. The feature code then calls
  `deferCompletion(command, key)`, where the key names that work (the process definition key), and
  later `ackCompletion(valueType, key)` when the work is done. Command distribution keeps all
  bookkeeping for this (D7); the feature stores nothing extra.
- The ACK tells the source whether work is still open: `completionDeferred = true` means
  "processed, not done yet". Deletion ACKs always carry the field, even when untracked, so the
  source can tell a new partition from an old one (D5).
- `ackCompletion` sends a `COMPLETE` command to the source with the existing command distribution
  to a single partition (`forPartition`, unordered), as `DELETE_COMPLETE` and batch operations
  already do. Its retries and ACK cover loss, so there is no new resend mechanism. `COMPLETE`
  carries the feature's report payload, which the legacy fallback needs (D5). On the source itself
  `COMPLETE` is written locally, since distributing to the own partition is a no-op.
- The source runs the command on its own partition too, before sending it to the others, as
  today. If its own share starts work, it defers like any other partition and is counted among
  the partitions it waits for.

**D4. The source aggregates completion and runs the hooks.**

- `withKey(k).inQueue(q).onAllAcknowledged(cmd).onAllCompleted(cmd).distribute(command)`; either
  hook is optional. Once every partition acknowledged, the source writes `FINISHED` and then the
  `onAllAcknowledged` command. Once every participant is COMPLETED, it writes `COMPLETED` and then
  the `onAllCompleted` command. Deletion's `onAllCompleted` hook is `Process:FULLY_DELETE`.
- Each receiver sets `completionDeferred` on its ACK (D3). `false`: the partition is COMPLETED at
  the ACK. `true`: the source waits for that partition's `COMPLETE`. An old receiver sends no field;
  its ACK counts as COMPLETED, as today, unless the feature's adapter says otherwise (D5).

**D5. Deletions started the old way finish the old way.** Today partition 1 keeps a pending set
per deletion and each partition reports with `DELETE_COMPLETE`. That path stays as is, behind a
deletion adapter; nothing is migrated.

- Tracked: only a deletion that a new broker starts on partition 1. Old receivers report to
  partition 1, and a new partition after scale-up copies its state from there, so only there does
  tracking see every report. New gateways therefore send deletions to partition 1
  (`DEPLOYMENT_PARTITION`, as deployments), instead of round-robin; internal routing, no API change.
  Deletions from before the upgrade, from an old gateway, and the #64586 orphan recovery stay on
  the old path.
- A partition always reports; the adapter makes sure the report lands. If its drain belongs to an
  old-path deletion, or the source does not track its `COMPLETE`, the adapter writes
  `DELETE_COMPLETE` as today. Partition 1 counts a `DELETE_COMPLETE` for the old-path deletion
  waiting on that partition, otherwise for the tracked one.
- An old receiver's ACK has no `completionDeferred` and does not count as done for deletion; its
  `DELETE_COMPLETE` does. Otherwise history could be deleted while it still runs instances.
- A receiver whose definition is still draining from an earlier deletion ACKs deferred; its
  report completes it.
- While a tracked deletion is open, a new deletion of the same definition is rejected as in
  progress.

**D6. Every step survives loss, duplication, reordering and failover.**

- All state changes are events with appliers, so nothing is lost on replay or leader change.
- ACK and report can arrive in either order, for example when the ACK is lost and resent. A report
  that arrives first marks the partition COMPLETED; the later ACK changes nothing.
- A duplicate `COMPLETE` is still acknowledged, so the sender stops retrying, and changes nothing.
- While a deferral exists, or its `COMPLETE` is not yet acknowledged, a redelivered command is
  acknowledged with `completionDeferred = true` without processing. A redelivery after the source
  acknowledged the report is processed again and ACKed: deletion rejects it as not found, or, with
  `deleteHistory`, takes the history path (a no-op for distributed commands) and writes `DELETED`.
- An unexpected processing error is not acknowledged, so the source keeps retrying, as today. Each
  attempt writes a rejection keyed by the distribution key (`PROCESSING_ERROR`, or
  `EXCEEDED_BATCH_RECORD_SIZE` without a reason). It is exported, but exporters index rejections
  only if configured to (`index.rejection` is false by default).
- Operators cannot change the mechanism: there is no API to cancel, complete or resend.

**D7. Protocol.**

- Commands: `CommandDistribution:COMPLETE` (sent with the existing single-partition distribution)
  and `Process:FULLY_DELETE` with its processor. Receiver events: `COMPLETION_DEFERRED`,
  `COMPLETION_REPORTED` (work done, `COMPLETE` sent), `COMPLETION_CONFIRMED` (written by command
  distribution when the `COMPLETE` distribution finishes). Source events: `PARTITION_COMPLETED`,
  `COMPLETED`. `COMMAND_DISTRIBUTION` is registered as a distributable value type. `STARTED` and `ACKNOWLEDGED` get new applier versions for
  tracked distributions: `STARTED` v2 stores the tracked completion and the source's own pending
  share, and `ACKNOWLEDGED` v2 records a participant as pending when its ACK says deferred.
  A distribution with only `onAllAcknowledged` also writes `STARTED` v2, so an old broker that
  takes over stops on it instead of finishing the distribution without writing the hook.
  Distributions without any hook keep writing v1. No intent is removed or deprecated and no
  applier is modified.
- Five new column families, all partition-local. On a receiving partition: work key → distribution
  (found again on `ackCompletion`) and distribution → open work (recognises a redelivered command; kept until the `COMPLETE` is
  acknowledged). On the source: the tracked distribution, the partitions still pending, and work key → distribution, kept until COMPLETED for the in-progress guard and legacy report
  routing (D5).
- New `CommandDistributionRecord` properties (`completionDeferred`, `completionKey`, both hooks,
  and `reportPayload` on `COMPLETE`) are omitted while unset. Today every declared property is
  written even at its default, and `STARTED` carries the full command, so this keeps every untracked record byte-identical. The one exception
  is the `ACKNOWLEDGE` command of a value type with a legacy adapter (D5); the source's events for
  it stay v1. There is no metadata or transport mark. The maximum command size never shrinks.
- Deletion details: receivers always defer, since they cannot tell whether a distribution is
  tracked; the source decides. A tracked source writes `DRAINING` with empty `drainPartitions`, so
  the unchanged applier adds no old-path entries. `COMPLETE` carries the `ProcessRecord` built at
  drain end (with `deleteHistory`), because the definition may already be gone. `completionKey` on
  `COMPLETE` names the original distribution. When the adapter turns an untracked `COMPLETE` into
  `DELETE_COMPLETE`, it reuses the `COMPLETE`'s record key, which was generated on the reporting
  partition, because partition 1 reads the reporter from that key.
- Exporter templates and golden files change; the protocol owners must approve. `reportPayload`
  is exported with `COMPLETE` and nested in its distribution records, so the templates map it as
  `enabled: false`, like `commandValue`. The Elasticsearch and OpenSearch `PREVIOUS_VERSION_MAPPER` must ignore the new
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
- An old source skips `COMPLETE` and never acknowledges it, so the distribution retries until the
  source is upgraded, and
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
- **Deferral kept in the feature's state.** Every adopter would need its own state.
- **The feature reports "done" on the ACK.** A redelivery rejected as a duplicate would lie.
- **Send ACK and `COMPLETE` through one queue so they never overtake.** The ACK is a one-shot
  message, not a distribution; a lost ACK is recovered by redelivery, so a late ACK after
  `COMPLETE` happens anyway. Queuing ACKs would change every distribution; "report first counts
  as both" is enough.
- **Block the queue until COMPLETED.** Deletion would block deployments.
- **Migrate legacy work.** The adapter is enough and needs no migration commands.
- **Keep hand-rolling per feature.** Suspension would be the third copy.

## Consequences

- Deletion keeps `DRAINING`. Tracked deletions stop using `PENDING_PROCESS_DELETIONS_PER_PARTITION`
  and `DELETE_COMPLETE`. Both stay behind the adapter for old work, old-gateway deletions, orphan
  recovery and replay.
- A tracked distribution writes `COMPLETED`; a deferring partition adds about ten records, most of them the `COMPLETE` distribution.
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

