# Zeebe Backup Segment Codec (`zeebe-backup-segment`)

Standalone library for streaming-backup object-store key addressing, history and snapshot manifests,
and (in follow-up changes) the `.seg` v1 wire format.

This module is intentionally free of broker, journal, Raft, RocksDB, `zeebe-protocol-impl`, and
ULID dependencies so brokers, restore tools, maintenance jobs, and downstream consumers share a
single lightweight codec.

## Object-store key layout (`LogId`, `BackupSegmentKey`)

```text
{cluster}/{tenant}/{partition}/{history}/{lastIndex:020d}-{rand:12hex}.seg
{cluster}/{tenant}/histories/{history}/{partition}.json
{cluster}/{tenant}/{partition}/snapshots/{snapshotId}/manifest.json
```

- `clusterId`, `tenantId`, and `snapshotId` segments are percent-encoded per RFC 3986 (everything
  outside `A-Za-z0-9-._~`, plus lone `.` and `..` segments to prevent path traversal).
- Numeric path components (`partitionId`, 20-digit zero-padded `lastIndex`) are formatted in ASCII
  independent of the JVM default locale.
- `BackupSegmentKey.tryParse(key)` accepts only canonical keys (so every parsed key round-trips to
  the exact listed object key) and returns `Optional.empty()` for unrecognized filenames.

## Manifests (`HistoryManifest`, `HistoryLineage`, `SnapshotManifest`)

- `HistoryManifest` is a sealed `Root | Fork` model describing one partition's history lineage and
  required `createdAt` timestamp; a `Fork` also records its `forkIndex` and `forkPosition`.
  `HistoryManifest.latest` selects the active history (latest `createdAt`, with lexicographic
  `historyId` tie-breaking, after excluding superseded ancestors). `HistoryLineage.resolve` walks ancestor links oldest-first and returns ordered
  `(afterIndex, throughIndex]` stretches, retaining inclusive fork-index stretches across empty
  forks.
- `SnapshotManifest` describes an archived snapshot's files and log positions (`isBefore` tests
  whether log replay can reach a checkpoint position from the snapshot).
- Both manifests serialize as flat JSON ignoring unknown properties for forward compatibility, while
  explicitly rejecting omitted or `null` required fields on read.

