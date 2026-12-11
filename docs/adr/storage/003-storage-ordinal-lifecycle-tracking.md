# The exporter tracks storage ordinal lifecycles and deletes finished ordinals' indices

**DRI**: Data Layer team

**Status**: Proposed

**Purpose**: Define how the Camunda exporter records the lifecycle of storage ordinals in
Elasticsearch/OpenSearch and when it may delete an ordinal's indices.

**Audience**: Engineers and AI coding agents working on the Camunda exporter
(`zeebe/exporters/camunda-exporter/`), `webapps-schema/`, `webapps-backup/`, or the engine's
storage ordinal lifecycle.

Relates to: camunda/camunda#56060 (Archiverless Exporter epic).

## Context

In archiverless mode the engine assigns every root entity — process instances, standalone
decision instances, batch operations and the like — a storage ordinal, and the exporter routes
all records of that entity to ordinal-suffixed indices. Once every entity in an ordinal has
completed and the retention period has elapsed, the ordinal's indices are dropped as a whole,
replacing the archiver's per-document moves. Ordinal indices are created on first write by
index templates.

The engine tracks each ordinal through the following states, announcing each change with a
cluster-wide record (names to be confirmed):

- `ACTIVE` ("active ordinal"): the engine assigns new root entities to the ordinal.
- `CLOSED` ("ordinal closed"): the ordinal no longer accepts new root entities, but those already in
  it carry on.
- `FINISHED` ("ordinal finished"): every root entity in the ordinal has finished. The engine sends
  this only after every relevant partition has confirmed it, and writes no further records for the
  ordinal.
- `DELETE_PENDING` ("ordinal retention elapsed"): the retention period has passed since the ordinal
  finished, so its indices may be deleted. This is also confirmed by every relevant partition first.

Dropping indices is irreversible, so the exporter needs durable, shared state recording where
each ordinal is in its lifecycle, with updates that stay correct under exporter replay, leader
changes, lagging exporters on other partitions, and restore from backup. This applies to
Elasticsearch and OpenSearch only.

## Decision

**D1. Each ordinal's lifecycle is one document in a dedicated index per physical tenant, with a
timestamp for every transition.**
The document is keyed by the ordinal and records its current state: one of the engine's states (see
Context), or one of the exporter's own deletion states, `DELETING` and `DELETED` (D5). Every
transition also sets a timestamp field named after the state it enters, for example `finishedAt` or
`deletedAt`, so the document keeps the history of when each transition happened rather than only the
latest one. A timestamp is written together with its transition and otherwise never changed; a state
that is skipped has none. The one exception is `deletingAt` (see D5). Transitions driven by an
engine record take that record's timestamp, so replaying produces the same values; transitions the
exporter makes itself, such as claiming an ordinal for deletion, use the exporter's clock. The index
is a plain index under the tenant's prefix; it is never ordinal-suffixed and never archived.
Physical tenants never share indices, so no tenant dimension is needed in the key.

The index is an eventually consistent view of the lifecycle. An ordinal's data can be exported, and
its indices created by index templates, before its "active ordinal" record is. An ordinal's indices
can briefly exist without a document in the ordinal index.

**D2. The engine owns the lifecycle; the exporter only records it.**
Each of the engine's lifecycle records (see Context) moves the ordinal's document to the matching
state, the first one creating it; the engine may add more records over time. Because the engine only
sends the finished and retention-elapsed records once every relevant partition has confirmed them,
the exporter neither tracks per-partition state, infers completion, nor calculates retention itself.
That confirmation covers the engine's processing, not exporting; exporter lag is left to D5.

**D3. Only partition 1's exporter writes, using forward-only transitions that are safe to repeat,
except when a deletion fails.**
Every write moves an ordinal from one state to a later one, setting the new state and its timestamp
together. The only backward transition is a failed deletion moving `DELETING` back to
`DELETE_PENDING` (D5). A transition that is already applied is a no-op, so replay never moves a
timestamp, and writes stay correct during leader-change overlap. There are two write paths.

Transitions driven by engine records are written by export handlers, as part of the exporter's bulk
flushes. Handlers do not read the document first, so each transition is a scripted upsert: the
upsert creates the document if it does not exist yet (normally from the "active ordinal" record),
and the script only moves the state forward and only sets timestamps that are not set yet, otherwise
doing nothing. Elasticsearch and OpenSearch run the script atomically per document and re-run it if
the document changes concurrently (`retry_on_conflict`), so no extra error handling is needed; a
failed flush is retried in full, which the script makes safe. Transitions for one ordinal in the
same flush are merged into one entity, so the handler keeps every timestamp it has seen, not just
the latest state. The write completes before the triggering record's position is acknowledged, so a
crash cannot lose it.

Transitions made by the deletion job (D5) — claiming an ordinal, moving it back after a failed
attempt, and marking it `DELETED` — read the document first and are conditioned on `if_seq_no` /
`if_primary_term`; on conflict the job re-reads and decides again.

**D4. The engine times retention; the exporter only adds a minimum delay as a safeguard.**
The engine uses the existing history retention settings, the same ones the archiver uses. An ordinal
becomes eligible for deletion only on the "ordinal retention elapsed" record, so retention is
deterministic under replay and independent of the exporter's clock. As a safeguard, the deletion job
also waits until a minimum delay has passed since `finishedAt` (D5), so a retention period set very
low still leaves lagging exporters time to catch up before indices are dropped.

**D5. Deletion is a partition-1 background job guarded by the data itself.**
The job claims a `DELETE_PENDING` ordinal, once the minimum delay since `finishedAt` has also
passed, by moving it to `DELETING`, which sets `deletingAt` and increments `deleteAttempts`. It then
verifies that the ordinal's indices contain no unfinished root entity (one not yet completed,
cancelled or failed) for any ordinal-controlled root type — process instances in list-view, batch
operations, and any root type added later, **each of which must declare this check**.

Because each partition exports its log in order, a root entity stored as finished implies its
earlier records on that partition were stored in the same flush or before it, so the check also
holds back deletion while an exporter lags. The exception is a flush that partly failed: bulk items
succeed independently and the exporter writes entities in first-insertion order, so the finished
root can be stored while an earlier record from the same flush is not. The exporter retries that
flush in full and does not acknowledge its position until it succeeds, so the gap lasts only while
the flush keeps failing. The job then drops the indices (not-found counts as success), records
`DELETED` as a tombstone, and on each run drops any index of a `DELETED` ordinal that templates have
recreated.

Reserved ordinals (≤ 1000) are never deleted.

An attempt fails when the check finds an unfinished root entity, when dropping an index fails (for
example with `snapshot_in_progress_exception`), or when an ordinal stays in `DELETING` past a
timeout measured from `deletingAt`, because the job stopped part way. The job then moves the
ordinal back to `DELETE_PENDING`, leaving `deletePendingAt` unchanged, and claims it again on a
later run, backing off further as `deleteAttempts` grows. Each new claim resets `deletingAt`,
which restarts the timeout for that attempt.

**D6. The ordinal-state index is backed up at Prio1.**
Snapshotting it before the data it controls means a restored ordinal state is never ahead of
the restored data, so recovery is repeating idempotent work: re-exported finished records
re-apply D3, and an interrupted deletion times out and is retried under D5.

## Alternatives considered

- **Per-partition export acknowledgements.** Each partition's exporter confirms it has exported
  an ordinal, via engine drain markers or an export-position watermark, on top of the engine's
  processing confirmation in D2. Rejected: it adds engine protocol that must stay consistent
  with dynamic partition scaling, while D5's data check gives the same protection except for
  an exporter that lags, or keeps failing a flush, beyond the retention period. A persistence
  barrier before deletion would need the same per-partition tracking.
- **The exporter calculates `deleteAfter` from `finishedAt`.** Rejected: it splits lifecycle
  decisions between the engine and the exporter, where one owner keeps them, and the retention they
  depend on, in one place.
- **Preventing index recreation at write time.** An exporter write guard backed by a
  deleted-ordinal cache, tombstone aliases, or explicit index creation instead of templates.
  Rejected for now as more machinery than the orphan sweep in D5 requires.

## Consequences

- The engine must provide the lifecycle records described in Context, send the finished and
  retention-elapsed records only after every relevant partition has confirmed, and write no records
  for an ordinal after "ordinal finished"; the exporter's correctness depends on this contract.
- Root types written directly as finished, such as standalone decision instances, give the D5 check
  nothing to observe, so for them the retention period, or the minimum delay if longer, alone covers
  exporter lag.
- An exporter that lags, or keeps failing a flush, for longer than the retention period, or the
  minimum delay if longer, can still cause premature deletion or short-lived recreated indices; this
  is accepted as it is already a broker-level incident (the log cannot be compacted).
- Late writes to a deleted ordinal briefly recreate partial "ghost" documents until the next
  sweep. A cached write guard can be added later if this shows up in practice.
- The ordinal-state index lags the data it describes, so it must not be relied on for real-time
  decisions; it suits the deletion job and diagnostics, which can wait for it to catch up.
- Every new state needs its own timestamp field, and so a mapping change for the ordinal-state
  index. In return each document shows when every transition happened, which helps diagnose a
  slow or stuck deletion.
- Every new ordinal-controlled root type must register its unfinished-entity check with the
  deletion job.
- Leaking is the failure mode: a lost or stuck transition delays deletion and never deletes
  early. A growing `deleteAttempts` shows an ordinal whose deletion keeps failing.

## Source

- [Archiverless Exporter epic](https://github.com/camunda/camunda/issues/56060)

