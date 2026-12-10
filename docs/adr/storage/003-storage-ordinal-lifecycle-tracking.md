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

Dropping indices is irreversible, so the exporter needs durable, shared state recording where
each ordinal is in its lifecycle, with updates that stay correct under exporter replay, leader
changes, lagging exporters on other partitions, and restore from backup. This applies to
Elasticsearch and OpenSearch only.

## Decision

**D1. Each ordinal's lifecycle is one document in a dedicated index per physical tenant.**
The document is keyed by the ordinal and records its state (`ACTIVE`, `DELETE_PENDING`,
`DELETING`, `DELETED`), `finishedAt` and `deleteAfter`. The index is a plain index under the
tenant's prefix; it is never ordinal-suffixed and never archived. Physical tenants never share
indices, so no tenant dimension is needed in the key.

**D2. The engine owns the lifecycle; the exporter only records it.**
A single cluster-wide engine record declaring an ordinal finished moves it to
`DELETE_PENDING`. The engine tracks partitions; the exporter neither tracks per-partition
state nor infers completion itself.

**D3. Only partition 1's exporter writes, using forward-only transitions under optimistic
concurrency.**
Every write is a transition from one state to a later one, conditioned on `if_seq_no` /
`if_primary_term`. On conflict the writer re-reads; a transition that is already applied is a
no-op. This keeps writes correct under replay and during leader-change overlap. The write
completes before the triggering record's position is acknowledged, so a crash cannot lose it.

**D4. Retention is per physical tenant, reusing the archiver's history retention, measured from
the engine's `finishedAt` timestamp.**
Engine timestamps keep `deleteAfter` deterministic under replay, independent of broker clocks.

**D5. Deletion is a partition-1 background job guarded by the data itself.**
The job claims an eligible ordinal by moving it to `DELETING`, then verifies that the ordinal's
indices contain no unfinished root entity (one not yet completed, cancelled or failed) for any
ordinal-controlled root type — process instances in list-view, batch operations, and any root
type added later, each of which must declare this check. Because each partition exports its log
in order, a root entity stored as finished implies its earlier records on that partition were
stored in the same flush or before it, so the check also holds back deletion while an exporter
lags. The exception is a flush that partly failed: bulk items succeed independently and the
exporter writes entities in first-insertion order, so the finished root can be stored while an
earlier record from the same flush is not. The exporter retries that flush in full and does not
acknowledge its position until it succeeds, so the gap lasts only while the flush keeps failing.
The job then drops the indices (not-found counts as success), records `DELETED` as a tombstone,
and on each run drops any index of a `DELETED` ordinal that templates have recreated. Reserved
ordinals (≤ 1000) are never deleted, and `snapshot_in_progress_exception` is retried on the next
run.

**D6. The ordinal-state index is backed up at Prio1.**
Snapshotting it before the data it controls means a restored ordinal state is never ahead of
the restored data, so recovery is repeating idempotent work: re-exported finished records
re-apply D3, and an interrupted deletion resumes under D5.

## Alternatives considered

- **Per-partition export acknowledgements.** Each partition's exporter confirms it has exported
  an ordinal, via engine drain markers or an export-position watermark. Rejected: the
  expected partition set must be captured consistently with dynamic partition scaling, adding
  engine protocol, while D5's data check gives the same protection except for an exporter that
  lags, or keeps failing a flush, beyond the retention period. A persistence barrier before
  deletion would need the same per-partition tracking.
- **Preventing index recreation at write time.** An exporter write guard backed by a
  deleted-ordinal cache, tombstone aliases, or explicit index creation instead of templates.
  Rejected for now as more machinery than the orphan sweep in D5 requires.

## Consequences

- The engine must provide a cluster-wide "ordinal finished" record and guarantee that no
  records for an ordinal are written after it; the exporter's correctness depends on this
  contract.
- Root types written directly as finished, such as standalone decision instances, give the D5
  check nothing to observe, so for them retention alone covers exporter lag.
- An exporter that lags, or keeps failing a flush, for longer than the retention period can
  still cause premature deletion or short-lived recreated indices; this is accepted as it is
  already a broker-level incident (the log cannot be compacted).
- Late writes to a deleted ordinal briefly recreate partial "ghost" documents until the next
  sweep. A cached write guard can be added later if this shows up in practice.
- Every new ordinal-controlled root type must register its unfinished-entity check with the
  deletion job.
- Leaking is the failure mode: a lost or stuck transition delays deletion and never deletes
  early.

## Source

- [Archiverless Exporter epic](https://github.com/camunda/camunda/issues/56060)

