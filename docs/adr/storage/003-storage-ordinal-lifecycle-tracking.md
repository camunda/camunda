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

In archiverless mode the engine assigns every root entity — process instances, standalone decision
instances, batch operations and the like — a storage ordinal, and the exporter routes all records of
that entity to ordinal-suffixed indices. Once every entity in an ordinal has finished and the
retention period has elapsed, the ordinal's indices are deleted as a whole, replacing the archiver's
per-document moves. Ordinal indices are created on first write by index templates. Ordinal 0 stands
in for the current main indices, and the other ordinals up to 1000 are reserved for future use.

The engine tracks each ordinal through the following states, announcing each change with a
cluster-wide record (names to be confirmed). It writes these records only to partition 1, and never
skips a state:

- `ACTIVE` ("active ordinal"): the engine assigns new root entities to the ordinal.
- `CLOSED` ("ordinal closed"): the ordinal no longer accepts new root entities, but those already in
  it carry on.
- `FINISHED` ("ordinal finished"): every root entity in the ordinal has finished. The engine sends
  this only after every relevant partition has confirmed it, and writes no further records for the
  ordinal.
- `DELETE_PENDING` ("ordinal retention elapsed"): the retention period has passed since the ordinal
  finished, so its indices may be deleted. This is also confirmed by every relevant partition first.

Deleting indices is irreversible, so the exporter needs durable, shared state recording where each
ordinal is in its lifecycle. Updates to it must stay correct when records are exported again
(replay), when the exporter's leader changes, when exporters on other partitions lag, and after a
restore from backup. This applies to Elasticsearch and OpenSearch only.

## Decision

**D1. Each ordinal's lifecycle is one document in an ordinal-state index per physical tenant, with a
timestamp for every transition.**
The ordinal-state index has one document per ordinal, with the ordinal as its id. The document
records the ordinal's current state: one of the engine's states (see Context), or one of the
exporter's own deletion states, `DELETING` and `DELETED` (D5). Every transition also sets a
timestamp field named after the state it enters, for example `finishedAt` or `deletedAt`, so the
document keeps the history of when each transition happened rather than only the latest one. A
timestamp is written together with its transition and otherwise never changed; the one exception is
`deletingAt` (see D5). Transitions driven by an engine record take that record's timestamp, so
exporting the record again produces the same values; transitions the exporter makes itself, such as
claiming an ordinal for deletion, use the exporter's clock. The ordinal-state index is a plain index
under the tenant's prefix; it is never ordinal-suffixed and never archived. Physical tenants never
share indices, so the document id needs no tenant part.

The ordinal-state index is an eventually consistent view of the lifecycle. An ordinal's data can be
exported, and its indices created by index templates, before its "active ordinal" record is, so an
ordinal's indices can briefly exist without a document.

**D2. The engine owns the lifecycle up to `DELETE_PENDING`; the exporter records it and handles
deletion.**
Each of the engine's lifecycle records (see Context) moves the ordinal's document to the matching
state; normally the first, "active ordinal", creates it. The engine may add more records over time.
Because the engine only sends the finished and retention-elapsed records once every relevant
partition has confirmed them, the exporter neither tracks per-partition state, works out completion,
nor calculates retention itself. That confirmation covers the engine's processing, not exporting;
exporter lag is handled by D5.

**D3. Only partition 1's exporter writes, using forward-only transitions that are safe to repeat,
except when a deletion fails.**
Every write moves an ordinal from one state to a later one, setting the new state and its timestamp
together. The only backward transition is a failed deletion moving `DELETING` back to
`DELETE_PENDING` (D5). A transition that is already applied changes nothing, so exporting a record
again never moves a timestamp, and writes stay correct when two exporter instances briefly run at
once during a leader change. There are two write paths.

Transitions driven by engine records are written by export handlers, as part of the exporter's
flushes (each flush is one bulk write of a batch of records). Handlers write without reading the
document first, so each transition is a scripted upsert: the upsert creates the document if it does
not exist yet, and the script only moves the state forward and only sets timestamps that are not set
yet, and otherwise does nothing. Elasticsearch and OpenSearch run the script atomically per document
and re-run it if the document changes at the same time (`retry_on_conflict`), so no extra error
handling is needed; a failed flush is retried in full, which the script makes safe. Transitions for
one ordinal in the same flush are merged into one entity, so the handler keeps every timestamp it
has seen, not just the latest state. The write completes before the record's position is
acknowledged, so a crash cannot lose it.

Transitions made by the deletion job (D5) — claiming an ordinal, moving it back after a failed
attempt, and marking it `DELETED` — read the document first and are conditioned on `if_seq_no` /
`if_primary_term`; on conflict the job re-reads and decides again.

**D4. The engine times retention; the exporter only adds a minimum delay as a safeguard.**
The engine uses the existing history retention settings, the same ones the archiver uses. An ordinal
becomes eligible for deletion only on the "ordinal retention elapsed" record, so retention gives the
same result when records are exported again and does not depend on the exporter's clock. As a
safeguard, the deletion job also waits until a minimum delay has passed since `finishedAt` (D5), so
a retention period set very low still gives lagging exporters time to catch up before indices are
deleted.

**D5. Deletion is a partition-1 background job guarded by the data itself.**
The job claims a `DELETE_PENDING` ordinal, once the minimum delay since `finishedAt` has also
passed, by moving it to `DELETING`, which sets `deletingAt` and increments `deleteAttempts`. It then
checks that the ordinal's indices contain no unfinished root entity (one not yet completed,
cancelled or failed) for any ordinal-controlled root type — process instances in the list view
index, batch operations, and any root type added later, **each of which must declare this check**.
If there is none, the job deletes the ordinal's indices (an index that is already gone counts as
success) and records `DELETED`, which stays as a tombstone. On each run it also deletes any index of
a `DELETED` ordinal that index templates have recreated (the sweep).

The check also holds back deletion while an exporter lags. Each partition exports its log in order,
so a root entity stored as finished means its earlier records on that partition were stored in the
same flush or before it. The exception is a flush that partly failed: bulk items succeed
independently and the exporter writes entities in first-insertion order, so the finished root can be
stored while an earlier record from the same flush is not. The exporter retries that flush in full
and does not acknowledge its position until it succeeds, so the gap lasts only while the flush keeps
failing.

Reserved ordinals (≤ 1000, see Context) are never deleted.

An attempt fails when the check finds an unfinished root entity, when deleting an index fails (for
example with `snapshot_in_progress_exception`), or when an ordinal stays in `DELETING` past a
timeout measured from `deletingAt`, because the job stopped part way. The job then moves the ordinal
back to `DELETE_PENDING`, leaving `deletePendingAt` unchanged, and claims it again on a later run,
backing off further as `deleteAttempts` grows. Each new claim resets `deletingAt`, which restarts
the timeout for that attempt.

**D6. The ordinal-state index is backed up first, at Prio1.**
Backing it up before the data it controls means a restored ordinal state is never ahead of the
restored data, so recovery only repeats safe work: lifecycle records exported again are re-applied
safely (D3), and an interrupted deletion times out and is retried (D5).

## Alternatives considered

- **Per-partition export acknowledgements.** Each partition's exporter confirms it has exported an
  ordinal, via engine drain markers or an export-position watermark, on top of the engine's
  processing confirmation in D2. Rejected: it adds engine protocol that must stay consistent with
  dynamic partition scaling, while D5's data check gives the same protection except for an exporter
  that lags, or keeps failing a flush, for longer than the retention period, or the minimum delay if
  longer. Making deletion wait until every partition has stored all of an ordinal's records would
  need the same per-partition tracking.
- **The exporter calculates `deleteAfter` from `finishedAt`.** Rejected: lifecycle decisions, and
  the retention they depend on, belong with one owner, the engine.
- **Preventing index recreation at write time.** An exporter write guard backed by a deleted-ordinal
  cache, tombstone aliases, or explicit index creation instead of templates. Rejected for now as
  more machinery than the sweep in D5.

## Consequences

- The engine must provide the lifecycle records described in Context, send the finished and
  retention-elapsed records only after every relevant partition has confirmed, and write no records
  for an ordinal after "ordinal finished"; the exporter's correctness depends on this contract.
- Root types written directly as finished, such as standalone decision instances, give the D5 check
  nothing to look for, so for them only the retention period, or the minimum delay if longer,
  protects against exporter lag.
- An exporter that lags, or keeps failing a flush, for longer than the retention period, or the
  minimum delay if longer, can still cause early deletion or briefly recreated indices; this is
  accepted, as it is already a broker-level incident (the log cannot be compacted).
- Late writes to a deleted ordinal briefly recreate its indices with partial documents until the
  next sweep. A cached write guard can be added later if this shows up in practice.
- The ordinal-state index lags the data it describes, so it must not be relied on for real-time
  decisions; it suits the deletion job and diagnostics, which can wait for it to catch up.
- Every new state needs its own timestamp field, and so a mapping change for the ordinal-state
  index. In return each document shows when every transition happened, which helps diagnose a slow
  or stuck deletion.
- Every new ordinal-controlled root type must register its unfinished-entity check with the deletion
  job.
- Failures err on the side of keeping data: a lost or stuck transition delays deletion but never
  deletes early. A growing `deleteAttempts` shows an ordinal whose deletion keeps failing.

## Source

- [Archiverless Exporter epic](https://github.com/camunda/camunda/issues/56060)

