# Zeebe Backup Segment Codec (`zeebe-backup-segment`)

Standalone codec and key-layout library for Zeebe streaming backups (`.seg` v1).

This module is intentionally free of broker, journal, Raft, RocksDB, `zeebe-protocol-impl`, and
ULID dependencies so brokers, restore tools, maintenance jobs, and downstream consumers share a
single lightweight codec.

## `.seg` v1 wire format

A `.seg` object is immutable once written and consists of three contiguous sections:

```text
+-----------------------------------+
| Body                              |  0 .. bodyLength - 1
|   Concatenated independent        |  zstd frames (level 3, checksum on,
|   zstd frames (windowLog <= 23)   |  <= 8 MiB window)
+-----------------------------------+
| Metadata block                    |  bodyLength .. objectSize - 79
|   Uncompressed binary KV map      |  protected by footer.metadataCrc32c
+-----------------------------------+
| Footer (78 bytes, little-endian)  |  objectSize - 78 .. objectSize - 1
|   Fixed trailer with CRC32C,      |  final 5 bytes: "ZSEG" + version (1)
|   "ZSEG" magic, formatVersion = 1 |
+-----------------------------------+
```

### Body

The body is one or more concatenated, independent zstd frames (each with a 4-byte zstd content
checksum and a decompression window of at most 2^23 bytes = 8 MiB). Frames are cut strictly on
journal entry boundaries so each frame can be fetched and decompressed independently via HTTP range
reads.

Inside each decompressed frame, journal entries appear back-to-back with no padding:

|      Field       |                                                                 Wire encoding                                                                 |
|------------------|-----------------------------------------------------------------------------------------------------------------------------------------------|
| `frameVersion`   | 1 byte, `= 1`                                                                                                                                 |
| `RecordMetadata` | SBE `MessageHeader` (8 bytes) + `RecordMetadata` block (`checksum` u64, `length` i32, from `journal-schema.xml`)                              |
| `RecordData`     | Exact `length` bytes of the serialized SBE `RecordData` message (`journal-schema.xml`), verified against `RecordMetadata.checksum` (`CRC32C`) |

- **Format size limit:** `RecordMetadata.length` is a v1 hard format limit of at most 256 MiB
  (`268,435,456` bytes) per serialized `RecordData` message and at least 28 bytes (SBE header +
  `index` + `asqn` + 4-byte `data` length prefix). Both writers and readers enforce this limit.
- **Verbatim SBE preservation:** `RecordData` bytes are carried untouched across upload, rollup, and
  restore so `CRC32C` checksums remain valid across SBE schema versions and entries can be appended
  back to a journal without re-encoding.

### Metadata block

Uncompressed little-endian binary key-value directory:

```text
u32   entryCount
entryCount x {
  u16 key
  u32 valueOffset   // relative to end of directory
  u32 valueLength
}
byte[] values
```

Defined keys in v1:

- **Key `1` (`KEY_IDENTITY`):** `i32 partitionId`, `u16 clusterLen`, UTF-8 `clusterId`,
  `u16 tenantLen`, UTF-8 `tenantId`.
- **Key `2` (`KEY_FRAME_INDEX`):** packed sequence of `(i64 firstPosition, i64 compressedOffset)`
  entries (16 bytes each). `firstPosition` is `-1` when a frame contains only non-application Raft
  entries. The first entry must have `compressedOffset == 0`, offsets must strictly increase and
  stay `< bodyLength`, and non-`-1` `firstPosition` values must strictly increase.
- **Unknown keys:** v1 readers preserve and skip unknown metadata keys verbatim. Non-empty value
  extents in the directory must be disjoint (zero-length values are allowed).

### Footer (78 bytes)

| Offset | Size |      Endianness       |                                             Field                                              |
|--------|------|-----------------------|------------------------------------------------------------------------------------------------|
| 0      | 16   | Big-endian (RFC 9562) | `historyId` (UUID)                                                                             |
| 16     | 8    | Little-endian         | `firstIndex`                                                                                   |
| 24     | 8    | Little-endian         | `lastIndex`                                                                                    |
| 32     | 8    | Little-endian         | `firstPosition` (`-1` if no application records)                                               |
| 40     | 8    | Little-endian         | `lastPosition` (`-1` if no application records)                                                |
| 48     | 8    | Little-endian         | `latestRecordTimestamp` (`-1` when no application records; disambiguated by position presence) |
| 56     | 8    | Little-endian         | `bodyLength`                                                                                   |
| 64     | 4    | Little-endian         | `metadataCrc32c` (CRC32C of the uncompressed metadata block)                                   |
| 68     | 1    | Unsigned byte         | `level` (`0` = broker L0 object, `1` = rollup L1 object)                                       |
| 69     | 4    | Little-endian         | `footerCrc32c` (CRC32C of footer bytes `[0..69)`)                                              |
| 73     | 4    | ASCII                 | `magic` (`"ZSEG"`)                                                                             |
| 77     | 1    | Unsigned byte         | `formatVersion` (`= 1`)                                                                        |

Placing `"ZSEG" + formatVersion` as the final 5 bytes allows a v1 reader inspecting a longer (or
shorter) future footer to fail cleanly with `BackupSegmentException.UnsupportedVersion` before
interpreting v1 offsets or checksums.

### Forward & backward compatibility rules

- **Format version:** `formatVersion != 1` with matching `"ZSEG"` magic raises
  `BackupSegmentException.UnsupportedVersion`; missing magic, truncated data, or bad CRC32C raises
  `BackupSegmentException.Corrupt`.
- **Metadata evolution:** additive keys in the metadata KV block are skipped and preserved by v1
  readers.
- **SBE evolution:** `RecordMetadata` and `RecordData` honor SBE `actingBlockLength` and pin minimum
  readable fixed extents to the original v1 fields (`12` bytes for `RecordMetadata`, `16` bytes /
  `28` total bytes for `RecordData`), so additive SBE fixed fields never break older or rebuilt v1
  readers.

## Reader and writer API (`BackupSegment`, `BackupSegmentWriter`)

- `BackupSegmentWriter.open(OutputStream, LogId, UUID[, Options])` — streams entries into zstd
  frames without buffering uncompressed frames on heap; any I/O failure is terminal so `finish()`
  can never emit a footer overstating coverage.
  - `writer.append(BackupSegmentEntryView)` — appends an entry, including a view reused by a cursor
    (for rollups), without copying it.
  - `writer.append(long checksum, DirectBuffer serializedRecord)` — appends a serialized journal
    `RecordData` message, on-heap or off-heap, after verifying its checksum and layout, without
    copying it.
- `BackupSegment.open(long objectSize, RangeFetcher)` — fetches and verifies footer + metadata (in
  one range request when metadata plus the 78-byte footer fit within 16 KiB, or two otherwise) and
  binds the fetcher to the returned `BackupSegment`:
  - `segment.openFrame(int frameIndex)` — fetches one compressed zstd frame into memory, verifies
    single-frame compressed bounds and the v1 zstd content-checksum flag, and streams its entries.
  - `segment.openEntriesFrom(long afterPosition)` — lazily fetches frames one at a time starting at
    the last frame with `firstPosition <= afterPosition + 1` (a frame starting at
    `afterPosition + 1` already holds the next record), returning an empty cursor with zero body
    fetches when `footer().positions()` is present and `last <= afterPosition` (segments without
    application records return their whole body).
  - `segment.bodyRangeFrom(long afterPosition)` — returns the compressed byte range from the frame
    `openEntriesFrom(afterPosition)` starts at to the end of the body, or empty when
    `footer().positions()` is present and `last <= afterPosition` (segments without application
    records return their whole body), so callers can stream all remaining frames through
    `openEntries` with one ranged object-store request instead of one request per frame.
- `BackupSegmentFooter.decode(byte[] tail)` — decodes and verifies the 78-byte footer from a tail
  slice.
- `BackupSegment.openEntries(InputStream, long bodyLength)` — constant-memory pull cursor streaming
  a full `.seg` body frame-by-frame without closing the caller's stream (enforcing zstd
  content-checksum flags and entry-per-frame boundaries identically to `openFrame`).
- `BackupSegment.readAll(InputStream, long bodyLength)` — eager convenience method copying all
  entries from a body into an in-memory `List`.
- `BackupSegmentEntryCursor.next()` — returns a `BackupSegmentEntryView` that is reused across
  entries and valid until the next `next()` or `close()`; entries are decoded in place in a 128 KiB
  slab, so iterating allocates nothing per entry. Call `view.copy()` to retain an entry.
- `BackupSegmentEntryCursor.records()` — adapts any full or ranged entry cursor into a
  `RawLogRecordCursor<IOException>` that plugs directly into `LogRecordReader.open(...)`.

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
  optional `createdAt` timestamp. `HistoryManifest.latest` selects the active history (strictly
  ordering undated manifests before every dated manifest, with lexicographic `historyId`
  tie-breaking). `HistoryLineage.resolve` walks ancestor links oldest-first and returns ordered
  `(afterIndex, throughIndex]` stretches, retaining inclusive fork-index stretches across empty
  forks.
- `SnapshotManifest` describes an archived snapshot's files and log positions (`isBefore` tests
  whether log replay can reach a checkpoint position from the snapshot).
- Both manifests serialize as flat JSON ignoring unknown properties for forward compatibility, while
  explicitly rejecting omitted or `null` required fields on read.

