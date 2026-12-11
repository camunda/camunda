/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.log.RetryingObjectReader.SegmentOutcome;
import io.camunda.zeebe.backup.log.RetryingObjectReader.Sleeper;
import io.camunda.zeebe.backup.log.SegmentListing.CandidateCheck;
import io.camunda.zeebe.backup.log.SegmentListing.Listed;
import io.camunda.zeebe.backup.log.SegmentListing.Probed;
import io.camunda.zeebe.backup.log.SegmentListing.Selection;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryView;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentVerifier;
import io.camunda.zeebe.backup.segment.HistoryLineage;
import io.camunda.zeebe.backup.segment.HistoryLineage.Stretch;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only view of the streaming backup log of a partition stored in an {@link ObjectStore}:
 * resolves history lineages, selects the snapshot to restore, streams verified journal entries
 * across history forks, and finds the uploaded objects covering an index range of one history.
 *
 * <p>Every object whose entries are streamed is first opened with its footer, metadata, and
 * embedded {@link LogId} verified, then read to its end and checked entry by entry with {@link
 * BackupSegmentVerifier}, even after the last requested entry was passed on. Objects that fail to
 * open this way are chosen and ignored like by {@link #segmentsCovering}, so streaming only fails
 * on them if no valid object holds the next entry. Entries are passed on before their object has
 * been read to the end, so callers must discard everything they received when a stream method
 * throws. If a broker-level object is deleted while it is read, for example because it was rolled
 * up, reading continues from a rollup object only after the rollup has been shown to hold the same
 * bytes for every entry already passed on.
 *
 * <p>All methods block on store I/O and must not run on actor threads. Transient store failures are
 * retried with backoff; every other failure throws {@link BackupLogException}. Instances are
 * stateless and thread-safe.
 */
public final class BackupLogView {

  static final int DEFAULT_LIST_PAGE_SIZE = 1_000;

  /** Reads of a selected object, or of its replacements, before its entries are given up on. */
  static final int MAX_ATTEMPTS_PER_OBJECT = 4;

  private static final Logger LOG = LoggerFactory.getLogger(BackupLogView.class);
  private static final long NO_TARGET_POSITION = -1;
  private static final int DIGEST_CHUNK_LENGTH = 64 * 1024;

  private final RetryingObjectReader reader;
  private final SnapshotArchive snapshotArchive;
  private final int listPageSize;

  public BackupLogView(final ObjectStore objectStore) {
    this(objectStore, Thread::startVirtualThread);
  }

  /**
   * Creates a view reading segment footers in parallel on {@code footerExecutor}; a direct executor
   * keeps every store read on the calling thread, so no read outlives an interrupted call.
   */
  public BackupLogView(final ObjectStore objectStore, final Executor footerExecutor) {
    this(objectStore, DEFAULT_LIST_PAGE_SIZE, footerExecutor, Thread::sleep);
  }

  BackupLogView(
      final ObjectStore objectStore,
      final int listPageSize,
      final Executor footerExecutor,
      final Sleeper sleeper) {
    if (listPageSize <= 0) {
      throw new IllegalArgumentException("Expected a positive page size, but got " + listPageSize);
    }
    reader = new RetryingObjectReader(objectStore, footerExecutor, sleeper);
    snapshotArchive = new SnapshotArchive(reader.retryingListAndGet());
    this.listPageSize = listPageSize;
  }

  /**
   * Resolves the histories, oldest first, that the journal of {@code historyId} on {@code logId}'s
   * partition consists of up to {@code throughIndex}, reading each ancestor's manifest directly.
   * See {@link HistoryLineage#resolve} for how fork boundaries are included.
   *
   * @throws BackupLogException if a manifest is missing, corrupt, or describes another history or
   *     partition, or the histories form a cycle
   */
  public HistoryLineage resolveLineage(
      final LogId logId, final UUID historyId, final long throughIndex) {
    return resolveLineage(logId, historyId, throughIndex, (id, manifest) -> {});
  }

  private HistoryLineage resolveLineage(
      final LogId logId,
      final UUID historyId,
      final long throughIndex,
      final BiConsumer<UUID, HistoryManifest> loaded) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    if (throughIndex < 0) {
      throw new IllegalArgumentException("Expected a non-negative index, but got " + throughIndex);
    }
    try {
      return HistoryLineage.resolve(
          historyId,
          logId.partitionId(),
          throughIndex,
          (id, partitionId) -> {
            final var manifest = loadHistoryManifest(logId, id);
            if (manifest != null) {
              loaded.accept(id, manifest);
            }
            return manifest;
          });
    } catch (final IOException | IllegalStateException e) {
      throw new BackupLogException(
          "Cannot resolve the lineage of history %s on partition %d: %s"
              .formatted(historyId, logId.partitionId(), e.getMessage()),
          e);
    }
  }

  /**
   * Selects the newest complete archived snapshot from which the journal of {@code historyId} can
   * be replayed up to {@code checkpointPosition}: its processed, last follow-up event, and maximum
   * exported positions all precede {@code checkpointPosition}, and its index lies on the lineage.
   *
   * <p>A snapshot tagged with a history must be tagged with {@code historyId} or one of its
   * ancestors, even one contributing no entries to the lineage because a later fork lies before its
   * fork index, and have its index at or before the fork index of every descendant of that history;
   * it may lie before the history's own fork index, since snapshots follow the processed, exported,
   * and uploaded log. A snapshot without a history tag cannot prove which fork it was taken on, so
   * it is only eligible as one of the root history. The snapshot's processed, last follow-up event,
   * and maximum exported positions must not exceed the fork position of any descendant: a snapshot
   * taken before a fork index may still hold state from records the fork abandoned.
   *
   * @throws BackupLogException if the store keeps failing, or a snapshot manifest is corrupt
   */
  public Optional<SnapshotManifest> selectSnapshot(
      final LogId logId, final UUID historyId, final long checkpointPosition) {
    final Predicate<SnapshotManifest> onLineage = snapshotsOnLineage(logId, historyId);
    try {
      return snapshotArchive.newestComplete(
          logId, manifest -> manifest.isBefore(checkpointPosition) && onLineage.test(manifest));
    } catch (final UncheckedIOException e) {
      // the archive's store retries listing and reading, so only parsing a manifest can fail here
      throw new BackupLogException(
          "Cannot select a snapshot of partition %d: %s"
              .formatted(logId.partitionId(), e.getMessage()),
          e);
    }
  }

  /**
   * Resolves the lineage of {@code historyId} once and returns whether a snapshot lies on it, as
   * {@link #selectSnapshot} requires of the snapshots it selects, regardless of its positions
   * relative to a checkpoint.
   *
   * @throws BackupLogException if the lineage cannot be resolved
   */
  public Predicate<SnapshotManifest> snapshotsOnLineage(final LogId logId, final UUID historyId) {
    final Map<UUID, HistoryManifest> manifests = new HashMap<>();
    resolveLineage(logId, historyId, Long.MAX_VALUE, manifests::put);
    return manifest -> isOnLineage(manifest, historyId, manifests);
  }

  /**
   * Returns whether {@link #selectSnapshot} may select {@code manifest} for replaying the journal
   * of {@code historyId} up to {@code checkpointPosition}, so that a snapshot named elsewhere, such
   * as in a backup descriptor, can be checked by the same rules.
   */
  public boolean isEligibleSnapshot(
      final LogId logId,
      final UUID historyId,
      final SnapshotManifest manifest,
      final long checkpointPosition) {
    return manifest.isBefore(checkpointPosition)
        && snapshotsOnLineage(logId, historyId).test(manifest);
  }

  /**
   * Returns the index at or before {@code maxIndex} to stream the journal of {@code historyId} from
   * so that it holds the record at {@code position}, or starts with the log if the log starts after
   * it. The lineage is walked back from {@code maxIndex}, one history's stretch after the other,
   * like {@link #segmentsCoveringBackTo} walks one history, until an object holding a record of the
   * stretch at or before {@code position} is found or the log starts. So walking back {@code n}
   * entries takes {@code O(log n)} listings, and a rollup holding an entry is found however late it
   * ends, such as {@code [1, 90]} while broker objects {@code [51, 60]} and {@code [61, 80]} it
   * replaced are still listed. Like there, a gap is found by examining every object listed after
   * it.
   *
   * <p>If the object holding {@code maxIndex} holds no records of its stretch, such as a
   * configuration entry uploaded right after a snapshot, or entries of a fork's stretch whose
   * records all precede the fork, and the first record on the lineage after it is at or before
   * {@code position}, streaming starts with that object's entries of the stretch, even if the
   * entries before them were never uploaded.
   *
   * @throws BackupLogException if the log does not hold {@code maxIndex}, or misses an entry
   *     between it and the record at {@code position}
   */
  public long streamStartTowardPosition(
      final LogId logId, final UUID historyId, final long position, final long maxIndex) {
    if (maxIndex < 1) {
      throw new IllegalArgumentException("Expected maxIndex >= 1, but got " + maxIndex);
    }
    final Map<UUID, HistoryManifest> manifests = new HashMap<>();
    // resolved past maxIndex, so that looking ahead of it can follow the forks after it
    final var stretches =
        resolveLineage(logId, historyId, Long.MAX_VALUE, manifests::put).stretches();
    long index = maxIndex;
    for (int stretch = stretches.size() - 1; stretch >= 0; stretch--) {
      final var current = stretches.get(stretch);
      if (index <= current.afterIndex()) {
        continue;
      }
      final int stretchIndex = stretch;
      final long stretchStart = current.afterIndex() + 1;
      final var manifest = manifests.get(current.historyId());
      final boolean holdsMaxIndex = index == maxIndex;
      final var coverage =
          walkBack(
              logId,
              current.historyId(),
              stretchStart,
              index,
              footer -> {
                final var firstRecord = firstRecordInStretch(footer, current, manifest);
                return firstRecord.isPresent()
                    ? firstRecord.getAsLong() <= position
                    : holdsMaxIndex
                        && footer.indices().first() <= maxIndex
                        && footer.indices().last() >= maxIndex
                        && recordsFollowFromAtMostPosition(
                            logId, stretches, stretchIndex, manifests, footer, position);
              },
              null);
      final var earliest = coverage.earliest();
      if (earliest == null) {
        throw missingEntry(
            logId, current.historyId(), position, maxIndex, index, coverage.ignoredInvalid());
      }
      // entries up to the fork index belong to the parent's stretch, even if an object holds them
      final long earliestIndex = Math.max(earliest.indices().first(), stretchStart);
      if (coverage.reachedTarget()) {
        return earliestIndex;
      }
      if (earliestIndex > stretchStart) {
        throw missingEntry(
            logId,
            current.historyId(),
            position,
            maxIndex,
            earliestIndex - 1,
            coverage.ignoredInvalid());
      }
      index = current.afterIndex();
    }
    return 1;
  }

  private static BackupLogException missingEntry(
      final LogId logId,
      final UUID historyId,
      final long position,
      final long maxIndex,
      final long missingIndex,
      final @Nullable BackupLogException ignoredInvalid) {
    return withIgnoredInvalid(
        missingIndex == maxIndex
            ? "Expected the log of history %s on partition %d to hold index %d, but it is missing"
                .formatted(historyId, logId.partitionId(), maxIndex)
            : "Expected the log of history %s on partition %d to hold every entry from position %d through index %d, but entry %d is missing"
                .formatted(historyId, logId.partitionId(), position, maxIndex, missingIndex),
        ignoredInvalid);
  }

  /** Names why an invalid object was ignored, as it may have held the missing entries. */
  private static BackupLogException withIgnoredInvalid(
      final String message, final @Nullable BackupLogException ignoredInvalid) {
    return ignoredInvalid == null
        ? new BackupLogException(message)
        : new BackupLogException(
            message + "; ignored an invalid segment: " + ignoredInvalid.getMessage(),
            ignoredInvalid);
  }

  /**
   * Whether the first record on the lineage after {@code recordless}, an object holding no records
   * of {@code stretches.get(stretch)}, is at or before {@code position}: streaming from it then
   * holds the record at {@code position}. Follows the objects holding the entries after it, and the
   * next history's fork, whose records continue right after its fork position. Returns false if it
   * cannot tell: no object holds the next entry, or the next one with records of the stretch also
   * holds entries of the stretch before {@code recordless}, which its records may belong to.
   */
  private boolean recordsFollowFromAtMostPosition(
      final LogId logId,
      final List<Stretch> stretches,
      final int stretch,
      final Map<UUID, HistoryManifest> manifests,
      final BackupSegmentFooter recordless,
      final long position) {
    final var current = stretches.get(stretch);
    final var manifest = manifests.get(current.historyId());
    final boolean forked = stretch < stretches.size() - 1;
    final long forkRecordsFrom =
        forked ? forkPosition(stretches.get(stretch + 1), manifests) + 1 : Long.MAX_VALUE;
    final long recordlessFrom = firstIndexInStretch(recordless, current);
    final long firstAfter = recordless.indices().last() + 1;
    try (final var listing =
        coverageListing(logId, current.historyId(), firstAfter, current.throughIndex())) {
      for (long next = firstAfter; next <= current.throughIndex(); ) {
        if (!(listing.select(next, candidate -> opensAsProbed(logId, candidate))
            instanceof final Selection.Found found)) {
          return false;
        }
        final var footer = found.segment().footer();
        final var firstRecord = firstRecordInStretch(footer, current, manifest);
        if (firstRecord.isPresent()) {
          // records after the fork index were abandoned for the next history's, which follow it
          final long firstOnLineage =
              footer.indices().last() > current.throughIndex()
                  ? Math.min(firstRecord.getAsLong(), forkRecordsFrom)
                  : firstRecord.getAsLong();
          return firstIndexInStretch(footer, current) >= recordlessFrom
              && firstOnLineage <= position;
        }
        next = footer.indices().last() + 1;
      }
    }
    return forkRecordsFrom <= position;
  }

  /** The position the history of {@code stretch}, which is not the lineage's first, forks at. */
  private static long forkPosition(
      final Stretch stretch, final Map<UUID, HistoryManifest> manifests) {
    return ((HistoryManifest.Fork) Objects.requireNonNull(manifests.get(stretch.historyId())))
        .forkPosition();
  }

  /** The first index of {@code stretch} that the object of {@code footer} holds. */
  private static long firstIndexInStretch(final BackupSegmentFooter footer, final Stretch stretch) {
    return Math.max(footer.indices().first(), stretch.afterIndex() + 1);
  }

  /**
   * The position of the first record of {@code stretch} that the object of {@code footer} holds, or
   * empty if it holds none. If the object also holds entries up to the fork index, the records of
   * the stretch continue right after the fork position, which the object's own first position does
   * not tell; it holds none of them if all its records precede the fork.
   */
  private static OptionalLong firstRecordInStretch(
      final BackupSegmentFooter footer,
      final Stretch stretch,
      final @Nullable HistoryManifest manifest) {
    if (footer.positions().isEmpty()) {
      return OptionalLong.empty();
    }
    final var positions = footer.positions().get();
    if (footer.indices().first() > stretch.afterIndex()) {
      return OptionalLong.of(positions.first());
    }
    // only a fork's stretch starts after an index an object can hold
    final long forkPosition =
        ((HistoryManifest.Fork) Objects.requireNonNull(manifest)).forkPosition();
    return positions.last() > forkPosition
        ? OptionalLong.of(forkPosition + 1)
        : OptionalLong.empty();
  }

  /**
   * Streams the entries of the journal of {@code historyId} from {@code fromIndex} up to and
   * including the entry whose last record is at {@code untilPosition}, following the lineage across
   * forks. Only entries on the lineage count: records in the part of an ancestor's object beyond
   * its fork index are never passed on.
   *
   * <p>The view passed to {@code consumer} is only valid during the call.
   *
   * @throws BackupLogException if the log is corrupt, has a gap, skips {@code untilPosition}, holds
   *     it in an entry with later records, or ends before it; entries already passed to {@code
   *     consumer} must then be discarded
   */
  public void streamUntilPosition(
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long untilPosition,
      final Consumer<BackupSegmentEntryView> consumer) {
    if (untilPosition < 0) {
      throw new IllegalArgumentException(
          "Expected a non-negative position, but got " + untilPosition);
    }
    stream(logId, historyId, fromIndex, Long.MAX_VALUE, untilPosition, consumer);
  }

  /**
   * Streams the entries {@code [fromIndex, toIndex]} of the journal of {@code historyId}, following
   * the lineage across forks.
   *
   * <p>The view passed to {@code consumer} is only valid during the call.
   *
   * @throws BackupLogException if the log is corrupt or does not hold every requested entry;
   *     entries already passed to {@code consumer} must then be discarded
   */
  public void streamIndexRange(
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long toIndex,
      final Consumer<BackupSegmentEntryView> consumer) {
    if (toIndex < fromIndex) {
      throw new IllegalArgumentException(
          "Expected toIndex >= fromIndex, but got [%d, %d]".formatted(fromIndex, toIndex));
    }
    stream(logId, historyId, fromIndex, toIndex, NO_TARGET_POSITION, consumer);
  }

  /**
   * Returns the last record position held by the uploaded objects of {@code historyId} alone, or
   * empty if they hold no records. This is an upper bound of what can be streamed: it does not
   * prove that the objects before it are free of gaps.
   *
   * <p>Listing starts at the first object that can hold {@code startAfterIndexHint}, an index known
   * to be uploaded, such as a snapshot index; if no object at or after the hint holds records, the
   * whole history is listed. Pass {@code 0} to list the whole history.
   *
   * <p>A segment that is corrupt, does not belong to {@code logId} or {@code historyId}, or cannot
   * be read is ignored if a valid segment holding records ends at or after its last index, or
   * reaches it through valid segments without records, as a sibling or rollup of it may.
   *
   * @throws BackupLogException if a segment that may hold the latest records is invalid or cannot
   *     be read, and no valid segment supersedes it
   */
  public OptionalLong latestCoveredPosition(
      final LogId logId, final UUID historyId, final long startAfterIndexHint) {
    return latestSegmentWithRecords(logId, historyId, startAfterIndexHint)
        .map(segment -> OptionalLong.of(segment.footer().positions().orElseThrow().last()))
        .orElse(OptionalLong.empty());
  }

  /**
   * Returns the uploaded object of {@code historyId} alone that holds the last record position, as
   * {@link #latestCoveredPosition} finds it, or empty if no object holds records. Its footer tells
   * the index the last record is at, which {@link #segmentsCoveringBackTo} can walk back from to
   * prove that no entry before it is missing.
   *
   * @throws BackupLogException if the object does not belong to {@code logId} or {@code historyId},
   *     or a footer is corrupt
   */
  public Optional<UploadedSegment> latestSegmentWithRecords(
      final LogId logId, final UUID historyId, final long startAfterIndexHint) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    if (startAfterIndexHint < 0) {
      throw new IllegalArgumentException(
          "Expected a non-negative index hint, but got " + startAfterIndexHint);
    }
    final String hintCursor = SegmentListing.startAfter(logId, historyId, startAfterIndexHint);
    if (hintCursor != null) {
      final var fromHint = latestSegmentWithRecords(logId, historyId, hintCursor);
      if (fromHint.isPresent()) {
        return fromHint;
      }
    }
    return latestSegmentWithRecords(logId, historyId, null);
  }

  /**
   * Returns the uploaded objects of {@code historyId} alone that together hold every entry of
   * {@code [fromIndex, toIndex]}, in index order, or empty if no valid object holds one of them.
   * Only footers and the metadata of chosen objects are read, not entries, so this proves that the
   * range was uploaded without a gap by objects of {@code logId}, not that the objects' bodies are
   * intact.
   *
   * <p>Listing starts at the first object that can hold {@code fromIndex}. For each next index, the
   * object holding it with the lowest last index is chosen, so objects overlapping a rollup, such
   * as {@code [51, 100]} inside {@code [1, 150]}, never hide it. Objects that are too short for a
   * footer, have a corrupt footer or metadata, have a footer not matching their key, or belong to
   * another log are ignored in favor of other objects holding the index, like ones deleted while
   * listing.
   *
   * @throws BackupLogException if the store keeps failing
   */
  public Optional<List<UploadedSegment>> segmentsCovering(
      final LogId logId, final UUID historyId, final long fromIndex, final long toIndex) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    if (fromIndex < 1 || toIndex < fromIndex) {
      throw new IllegalArgumentException(
          "Expected 1 <= fromIndex <= toIndex, but got [%d, %d]".formatted(fromIndex, toIndex));
    }
    try (final var listing = coverageListing(logId, historyId, fromIndex, toIndex)) {
      final List<UploadedSegment> segments = new ArrayList<>();
      for (long next = fromIndex; next <= toIndex; ) {
        if (!(listing.select(next, candidate -> opensAsProbed(logId, candidate))
            instanceof final Selection.Found found)) {
          return Optional.empty();
        }
        final var footer = found.segment().footer();
        segments.add(new UploadedSegment(found.segment().object().key(), footer));
        next = footer.indices().last() + 1;
      }
      return Optional.of(List.copyOf(segments));
    }
  }

  /**
   * Returns the uploaded objects of {@code historyId} alone that hold every entry from some index
   * through {@code toIndex} without a gap, in index order: back to the latest object holding a
   * record at or before {@code position}, or else back to index 1 or to the first index after a
   * gap. Returns an empty list if no valid object holds {@code toIndex}. Objects are chosen and
   * verified like by {@link #segmentsCovering}.
   *
   * <p>The history is listed in windows ending right before the objects found so far, each as long
   * as the entries found so far, so finding {@code n} entries takes {@code O(log n)} listings, and
   * footers are only read for the window being walked. A gap is found by examining every object
   * listed after it, like {@link #segmentsCovering} does; the walk then continues with one new
   * listing from the start of the last run their footers cover, skipping every earlier gap in the
   * window at once.
   *
   * @throws BackupLogException if the store keeps failing
   */
  public List<UploadedSegment> segmentsCoveringBackTo(
      final LogId logId, final UUID historyId, final long toIndex, final long position) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    if (toIndex < 1) {
      throw new IllegalArgumentException("Expected toIndex >= 1, but got " + toIndex);
    }
    final List<UploadedSegment> covering = new ArrayList<>();
    walkBack(logId, historyId, 1, toIndex, holdsRecordAtOrBefore(position), covering);
    return List.copyOf(covering);
  }

  /**
   * Returns whether the uploaded objects of {@code historyId} alone hold every entry without a gap
   * from one holding a record at or before {@code position} through {@code toIndex}, walking back
   * like {@link #segmentsCoveringBackTo}. Only the earliest object found is kept, so memory does
   * not grow with the number of objects walked. Returns false if no valid object holds {@code
   * toIndex}, or the walk reaches index 1 or a gap first.
   *
   * @throws BackupLogException if the store keeps failing, or an invalid object was ignored where
   *     the walk reaches a gap, as it may have held the missing entries
   */
  public boolean hasContiguousCoverageBackTo(
      final LogId logId, final UUID historyId, final long toIndex, final long position) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    if (toIndex < 1) {
      throw new IllegalArgumentException("Expected toIndex >= 1, but got " + toIndex);
    }
    final var coverage =
        walkBack(logId, historyId, 1, toIndex, holdsRecordAtOrBefore(position), null);
    if (coverage.reachedTarget()) {
      return true;
    }
    final var ignoredInvalid = coverage.ignoredInvalid();
    if (ignoredInvalid != null) {
      final var earliest = coverage.earliest();
      final long missingIndex = earliest == null ? toIndex : earliest.indices().first() - 1;
      throw missingEntry(logId, historyId, position, toIndex, missingIndex, ignoredInvalid);
    }
    return false;
  }

  /**
   * Returns the last record position of the uploaded objects of {@code historyId} alone that hold
   * every entry without a gap from one holding a record at or before {@code anchorPosition}, as
   * {@link #hasContiguousCoverageBackTo} walks back to, onward up to {@code maxIndex}, if that
   * position is past {@code anchorPosition}. So for a log missing entries after the anchor, it
   * tells how far the log can be streamed from the anchor until the first missing entry. Objects
   * are chosen and verified like by {@link #segmentsCovering}.
   *
   * <p>Walks forward from {@code startIndex}, an index at or before the one holding the record at
   * {@code anchorPosition}, such as a snapshot's index, with one listing at a time. A gap before
   * the record at {@code anchorPosition} is passed by continuing with the first object after it.
   * Like {@link #segmentsCovering}, a gap is found by examining every object listed after it, so a
   * walk reads up to every footer through {@code maxIndex}; prefer {@link
   * #hasContiguousCoverageBackTo} for a log that is likely free of gaps.
   *
   * @throws BackupLogException if the store keeps failing, or an invalid object was ignored where
   *     the walk reaches a gap, as it may have held the missing entries
   */
  public OptionalLong contiguousPositionFrom(
      final LogId logId,
      final UUID historyId,
      final long startIndex,
      final long anchorPosition,
      final long maxIndex) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    if (startIndex < 1 || maxIndex < startIndex) {
      throw new IllegalArgumentException(
          "Expected 1 <= startIndex <= maxIndex, but got [%d, %d]".formatted(startIndex, maxIndex));
    }
    long next = startIndex;
    // the last record position of the run of objects walked since the last gap, if it holds any
    long runLastPosition = -1;
    var listing = coverageListing(logId, historyId, next, maxIndex);
    try {
      while (next <= maxIndex) {
        switch (listing.select(next, candidate -> opensAsProbed(logId, candidate))) {
          case final Selection.Found found -> {
            final var footer = found.segment().footer();
            final var positions = footer.positions();
            if (positions.isPresent()) {
              if (runLastPosition < 0 && positions.get().first() > anchorPosition) {
                // the run's records start after the anchor, and so do those of every later run
                return OptionalLong.empty();
              }
              runLastPosition = positions.get().last();
            }
            next = footer.indices().last() + 1;
          }
          case final Selection.Missing missing -> {
            final var ignoredInvalid = missing.firstInvalid();
            if (ignoredInvalid != null) {
              throw missingEntry(logId, historyId, anchorPosition, maxIndex, next, ignoredInvalid);
            }
            final var nextAvailable = missing.nextAvailable();
            if (runLastPosition >= anchorPosition || nextAvailable == null) {
              return positionPast(runLastPosition, anchorPosition);
            }
            // the gap precedes the anchor, so the anchor can only be held by a run after it
            runLastPosition = -1;
            next = nextAvailable.footer().indices().first();
            listing.close();
            listing = coverageListing(logId, historyId, next, maxIndex);
          }
        }
      }
      return positionPast(runLastPosition, anchorPosition);
    } finally {
      listing.close();
    }
  }

  private static OptionalLong positionPast(final long position, final long anchorPosition) {
    return position > anchorPosition ? OptionalLong.of(position) : OptionalLong.empty();
  }

  private static Predicate<BackupSegmentFooter> holdsRecordAtOrBefore(final long position) {
    return footer -> footer.positions().filter(held -> held.first() <= position).isPresent();
  }

  /**
   * Walks the objects of {@code historyId} back from {@code toIndex} to the latest object {@code
   * isTarget} accepts, or else to {@code fromIndex} or to the first index after a gap; see {@link
   * #segmentsCoveringBackTo}. Objects starting before {@code fromIndex} may be found, but no window
   * starts before it.
   *
   * <p>Each window is reduced while it is listed, so only the earliest object found is kept, unless
   * {@code collected} is given: the objects found, from the target on, are then added to it in
   * index order.
   */
  private BackwardCoverage walkBack(
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long toIndex,
      final Predicate<BackupSegmentFooter> isTarget,
      final @Nullable List<UploadedSegment> collected) {
    BackupSegmentFooter earliest = null;
    long end = toIndex;
    long windowLength = 1;
    while (end >= fromIndex) {
      final long windowStart = Math.max(fromIndex, end - windowLength + 1);
      final List<UploadedSegment> windowObjects = new ArrayList<>();
      final var window =
          runEndingAt(
              logId,
              historyId,
              windowStart,
              end,
              isTarget,
              collected == null ? null : windowObjects);
      if (collected != null) {
        collected.addAll(0, windowObjects);
      }
      final var windowEarliest = window.earliest();
      if (windowEarliest == null) {
        return new BackwardCoverage(earliest, false, window.ignoredInvalid());
      }
      if (window.reachedTarget() || windowEarliest.indices().first() > windowStart) {
        // the window holds the target, or has a gap right before the objects found
        return window;
      }
      earliest = windowEarliest;
      windowLength = toIndex - earliest.indices().first() + 1;
      end = earliest.indices().first() - 1;
    }
    return new BackwardCoverage(earliest, false, null);
  }

  /**
   * Reduces the gap-free objects holding {@code [start, end]}, or, if there is a gap, those holding
   * the entries after the last gap through {@code end}, to the latest one {@code isTarget} accepts,
   * or else to the first one; no earliest object if no valid object holds {@code end}. If {@code
   * kept} is given, the objects from the one reduced to on are added to it in index order.
   */
  private BackwardCoverage runEndingAt(
      final LogId logId,
      final UUID historyId,
      final long start,
      final long end,
      final Predicate<BackupSegmentFooter> isTarget,
      final @Nullable List<UploadedSegment> kept) {
    var listing = coverageListing(logId, historyId, start, end);
    try {
      BackupSegmentFooter runStart = null;
      BackupSegmentFooter latestTarget = null;
      BackupLogException ignoredInvalid = null;
      for (long next = start; next <= end; ) {
        switch (listing.select(next, candidate -> opensAsProbed(logId, candidate))) {
          case Selection.Found found -> {
            final var footer = found.segment().footer();
            final boolean target = isTarget.test(footer);
            if (runStart == null) {
              runStart = footer;
            }
            if (target) {
              latestTarget = footer;
            }
            if (kept != null) {
              if (target) {
                kept.clear();
              }
              kept.add(new UploadedSegment(found.segment().object().key(), footer));
            }
            next = footer.indices().last() + 1;
          }
          case Selection.Missing missing -> {
            // the listing examined every later object, so continue with a new one from where the
            // last run their footers cover starts, past every earlier gap
            ignoredInvalid = missing.firstInvalid();
            runStart = null;
            latestTarget = null;
            if (kept != null) {
              kept.clear();
            }
            next = missing.lastRunFrom();
            listing.close();
            if (next > end) {
              return new BackwardCoverage(null, false, ignoredInvalid);
            }
            listing = coverageListing(logId, historyId, next, end);
          }
        }
      }
      return latestTarget != null
          ? new BackwardCoverage(latestTarget, true, ignoredInvalid)
          : new BackwardCoverage(runStart, false, ignoredInvalid);
    } finally {
      listing.close();
    }
  }

  private SegmentListing coverageListing(
      final LogId logId, final UUID historyId, final long fromIndex, final long toIndex) {
    return new SegmentListing(reader, logId, historyId, fromIndex, toIndex, listPageSize, true);
  }

  /**
   * Accepts {@code candidate} if it opens with verified metadata of {@code logId} and the footer it
   * was probed with; logs why an object that still exists does not.
   */
  private CandidateCheck opensAsProbed(final LogId logId, final Probed candidate) {
    final String key = candidate.object().key();
    return switch (reader.openSegment(candidate.object(), logId)) {
      case SegmentOutcome.Opened opened when opened.segment().footer().equals(candidate.footer()) ->
          CandidateCheck.Accepted.INSTANCE;
      case SegmentOutcome.Opened replaced -> {
        LOG.warn("Ignoring segment {}, which was replaced after its footer was read", key);
        yield CandidateCheck.Rejected.INSTANCE;
      }
      case SegmentOutcome.Vanished ignored -> CandidateCheck.Vanished.INSTANCE;
      case SegmentOutcome.Invalid invalid -> {
        LOG.warn("Ignoring invalid segment {}", key, invalid.error());
        yield new CandidateCheck.Invalid(invalid.error());
      }
    };
  }

  /**
   * Lists the history once, front to back, holding only the latest page with segments and the
   * outcome of probing the earlier pages, and returns the newest valid segment holding records,
   * whose metadata was verified. Listed again from the start if a segment that may hold the latest
   * records is deleted before it is read, as a rollup replacing it may then be listed.
   */
  private Optional<UploadedSegment> latestSegmentWithRecords(
      final LogId logId, final UUID historyId, final @Nullable String startAfter) {
    for (int attempt = 1; ; attempt++) {
      final String vanishedKey;
      switch (latestWithRecords(logId, historyId, startAfter)) {
        case LatestProbe.NoRecords ignored -> {
          return Optional.empty();
        }
        case final LatestProbe.WithRecords latest -> {
          return Optional.of(new UploadedSegment(latest.segment().object().key(), latest.footer()));
        }
        case final LatestProbe.Failed failed -> throw failed.error();
        case final LatestProbe.Vanished vanished -> vanishedKey = vanished.key();
      }
      if (attempt >= MAX_ATTEMPTS_PER_OBJECT) {
        throw BackupLogException.storeFailure(
            "Failed to read the latest position of history %s on partition %d after %d attempts; segment %s was deleted"
                .formatted(historyId, logId.partitionId(), attempt, vanishedKey),
            null);
      }
    }
  }

  /**
   * Probes the latest page with segments, falling back to the outcome of the earlier pages. A
   * failure on an earlier page thus only surfaces if no later page has a valid segment holding
   * records. Segments ending at the same index are always probed together, even if a page boundary
   * splits them, so a valid sibling or rollup supersedes an unreadable one.
   */
  private LatestProbe.Resolved latestWithRecords(
      final LogId logId, final UUID historyId, final @Nullable String startAfter) {
    final String prefix = logId.segmentsPrefix(historyId);
    LatestProbe.Resolved earlier = LatestProbe.NoRecords.INSTANCE;
    List<Listed> latestPage = List.of();
    String cursor = startAfter;
    while (true) {
      final var page = reader.list(prefix, cursor, listPageSize);
      if (page.isEmpty()) {
        break;
      }
      final var matching = SegmentListing.matching(page, logId, historyId);
      if (!matching.isEmpty()) {
        final int siblingsFrom =
            trailingSiblingsFrom(latestPage, matching.getFirst().key().lastIndex());
        earlier =
            LatestProbe.resolve(
                latestWithRecords(latestPage.subList(0, siblingsFrom), logId, historyId), earlier);
        final List<Listed> next =
            new ArrayList<>(latestPage.subList(siblingsFrom, latestPage.size()));
        next.addAll(matching);
        latestPage = next;
      }
      if (page.size() < listPageSize) {
        break;
      }
      cursor = page.getLast().key();
    }
    return LatestProbe.resolve(latestWithRecords(latestPage, logId, historyId), earlier);
  }

  /**
   * The position of the first of the segments at the end of {@code page} ending at {@code index}.
   */
  private static int trailingSiblingsFrom(final List<Listed> page, final long index) {
    int from = page.size();
    while (from > 0 && page.get(from - 1).key().lastIndex() == index) {
      from--;
    }
    return from;
  }

  /**
   * Probes segments from the end of {@code segments}, which are ordered by last index, until a
   * valid one holds records. A segment that was deleted or cannot be read may hold the latest
   * records, so its failure is only superseded by a valid segment holding records that ends at or
   * after its last index, or that reaches the first index of a chain of valid segments without
   * records leading up to it. Once no remaining segment can reach that far, the failure is
   * returned; if the segments end first, it is returned as {@link LatestProbe.Unresolved} for the
   * earlier pages to supersede.
   */
  private LatestProbe latestWithRecords(
      final List<Listed> segments, final LogId logId, final UUID historyId) {
    LatestProbe.Unresolved unresolved = null;
    for (final Listed segment : segments.reversed()) {
      if (unresolved != null && segment.key().lastIndex() < unresolved.reachIndex()) {
        return unresolved.failure();
      }
      switch (probe(segment, logId, historyId, unresolved != null)) {
        case final SegmentProbe.Valid valid when valid.footer().positions().isPresent() -> {
          return new LatestProbe.WithRecords(segment, valid.footer());
        }
        case final SegmentProbe.Valid valid -> {
          if (unresolved != null) {
            unresolved = unresolved.coveredFrom(valid.footer().indices().first());
            if (unresolved.reachIndex() < 1) {
              return unresolved;
            }
          }
        }
        case final LatestProbe.Unread failure -> {
          if (unresolved == null) {
            unresolved = new LatestProbe.Unresolved(failure, segment.key().lastIndex());
          }
        }
      }
    }
    return unresolved == null ? LatestProbe.NoRecords.INSTANCE : unresolved;
  }

  /**
   * Reads the footer of {@code segment}, and opens it with its metadata verified if it holds
   * records or if {@code verifyRecordless}.
   */
  private SegmentProbe probe(
      final Listed segment,
      final LogId logId,
      final UUID historyId,
      final boolean verifyRecordless) {
    final String key = segment.object().key();
    try {
      final var footer = reader.footer(segment.object()).footer();
      if (footer.isEmpty()) {
        return new LatestProbe.Vanished(key);
      }
      final var probed = SegmentListing.requireMatchingFooter(segment, footer.get(), historyId);
      if (probed.positions().isEmpty() && !verifyRecordless) {
        return new SegmentProbe.Valid(probed);
      }
      return switch (reader.openSegment(segment.object(), logId)) {
        case final SegmentOutcome.Opened opened ->
            new SegmentProbe.Valid(
                SegmentListing.requireMatchingFooter(
                    segment, opened.segment().footer(), historyId));
        case SegmentOutcome.Vanished ignored -> new LatestProbe.Vanished(key);
        case final SegmentOutcome.Invalid invalid -> new LatestProbe.Failed(invalid.error());
      };
    } catch (final BackupLogException e) {
      if (Thread.currentThread().isInterrupted()) {
        throw e;
      }
      return new LatestProbe.Failed(e);
    }
  }

  private void stream(
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long toIndex,
      final long untilPosition,
      final Consumer<BackupSegmentEntryView> consumer) {
    Objects.requireNonNull(consumer, "consumer");
    if (fromIndex < 1) {
      throw new IllegalArgumentException("Expected fromIndex >= 1, but got " + fromIndex);
    }
    final Map<UUID, HistoryManifest> manifests = new HashMap<>();
    final var lineage = resolveLineage(logId, historyId, toIndex, manifests::put);
    new LogStream(logId, fromIndex, untilPosition, consumer).run(lineage, manifests, toIndex);
  }

  /**
   * Walks the manifests loaded for the lineage from {@code historyId} to the root, so that every
   * fork passed before reaching the snapshot's history descends from it, including forks of
   * histories that contribute no entries to the lineage.
   */
  private static boolean isOnLineage(
      final SnapshotManifest manifest,
      final UUID historyId,
      final Map<UUID, HistoryManifest> manifests) {
    long throughIndex = Long.MAX_VALUE;
    HistoryManifest history = Objects.requireNonNull(manifests.get(historyId));
    while (true) {
      final boolean isSnapshotHistory =
          manifest
              .historyId()
              .map(history.historyId()::equals)
              .orElse(history instanceof HistoryManifest.Root);
      if (isSnapshotHistory) {
        // a snapshot may lie below its history's fork index: snapshot indices follow the minimum
        // of the processed, exported, and uploaded log
        return manifest.index() <= throughIndex;
      }
      switch (history) {
        case HistoryManifest.Root ignored -> {
          return false;
        }
        case final HistoryManifest.Fork fork -> {
          final long forkPosition = fork.forkPosition();
          if (manifest.processedPosition() > forkPosition
              || manifest.lastFollowupEventPosition() > forkPosition
              || manifest.maxExportedPosition() > forkPosition) {
            return false;
          }
          throughIndex = Math.min(throughIndex, fork.forkIndex());
          history = Objects.requireNonNull(manifests.get(fork.parentHistoryId()));
        }
      }
    }
  }

  private @Nullable HistoryManifest loadHistoryManifest(final LogId logId, final UUID historyId)
      throws IOException {
    final String key = logId.historyManifestKey(historyId);
    final var json = reader.get(key);
    if (json.isEmpty()) {
      return null;
    }
    try {
      return HistoryManifest.fromJson(json.get());
    } catch (final IOException | RuntimeException e) {
      throw new IOException("Corrupt history manifest " + key, e);
    }
  }

  private static MessageDigest newDigest() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (final NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by every Java platform", e);
    }
  }

  private static byte[] currentDigest(final MessageDigest digest) {
    try {
      return ((MessageDigest) digest.clone()).digest();
    } catch (final CloneNotSupportedException e) {
      throw new IllegalStateException("SHA-256 digests are cloneable on every Java platform", e);
    }
  }

  /**
   * One stream request: walks the lineage stretch by stretch and object by object, passing on each
   * requested entry once, in index order. Used once and discarded.
   */
  private final class LogStream {

    private final LogId logId;
    private final long untilPosition;
    private final Consumer<BackupSegmentEntryView> consumer;
    private final byte[] digestChunk = new byte[DIGEST_CHUNK_LENGTH];
    private long nextIndex;
    private long lastPassedPosition = -1;
    private boolean targetReached;

    private LogStream(
        final LogId logId,
        final long fromIndex,
        final long untilPosition,
        final Consumer<BackupSegmentEntryView> consumer) {
      this.logId = logId;
      this.untilPosition = untilPosition;
      this.consumer = consumer;
      nextIndex = fromIndex;
    }

    private void run(
        final HistoryLineage lineage,
        final Map<UUID, HistoryManifest> manifests,
        final long toIndex) {
      for (final Stretch stretch : lineage.stretches()) {
        if (nextIndex == stretch.afterIndex() + 1) {
          enterHistory(stretch.historyId(), manifests);
        }
        final long lastIndex = Math.min(stretch.throughIndex(), toIndex);
        if (nextIndex > lastIndex) {
          continue;
        }
        var listing = newListing(stretch.historyId(), lastIndex);
        try {
          while (nextIndex <= lastIndex && !targetReached) {
            switch (listing.select(nextIndex, candidate -> opensAsProbed(logId, candidate))) {
              case Selection.Found found -> {
                if (streamObject(stretch.historyId(), found.segment(), lastIndex)) {
                  listing.close();
                  listing = newListing(stretch.historyId(), lastIndex);
                }
              }
              case Selection.Missing missing -> throw missingEntry(stretch.historyId(), missing);
            }
          }
        } finally {
          listing.close();
        }
        if (targetReached) {
          return;
        }
      }
      if (untilPosition != NO_TARGET_POSITION) {
        throw new BackupLogException(
            "Expected a record at position %d on partition %d, but the log ends before index %d"
                .formatted(untilPosition, logId.partitionId(), nextIndex));
      }
    }

    /**
     * The start of a history tells where the next record must continue: after the fork position, or
     * after position 0 at the root's first index. A position known from earlier records or an
     * earlier history start must equal it, even if the parent passed on no records since.
     */
    private void enterHistory(final UUID historyId, final Map<UUID, HistoryManifest> manifests) {
      final long continuesAfter =
          switch (Objects.requireNonNull(manifests.get(historyId))) {
            case final HistoryManifest.Fork fork -> fork.forkPosition();
            case HistoryManifest.Root ignored -> 0;
          };
      if (lastPassedPosition < 0) {
        lastPassedPosition = continuesAfter;
      } else if (lastPassedPosition != continuesAfter) {
        throw new BackupLogException(
            "Expected the records before history %s on partition %d to end at its fork position %d, but they end at position %d"
                .formatted(historyId, logId.partitionId(), continuesAfter, lastPassedPosition));
      }
    }

    private SegmentListing newListing(final UUID historyId, final long lastIndex) {
      return new SegmentListing(
          reader, logId, historyId, nextIndex, lastIndex, listPageSize, readsAhead());
    }

    /**
     * Streaming up to a position reads no footers ahead: the target may lie in an earlier object
     * than the last index to stream, even one ending before a fork index.
     */
    private boolean readsAhead() {
      return untilPosition == NO_TARGET_POSITION;
    }

    /**
     * Passes on the entries {@code [nextIndex, min(object end, lastIndex)]} of {@code planned},
     * reading a replacement if the object is deleted while it is read, or reading the object again
     * after a transient failure. Returns whether a replacement was read.
     */
    private boolean streamObject(final UUID historyId, final Probed planned, final long lastIndex) {
      final long passFrom = nextIndex;
      final var passedDigest = newDigest();
      Probed current = planned;
      boolean replaced = false;
      final var backoff = RetryingObjectReader.newBackoff();
      for (int attempt = 1; ; attempt++) {
        final var outcome = readObject(current, passFrom, lastIndex, passedDigest);
        switch (outcome) {
          case ReadOutcome.Complete ignored -> {
            return replaced;
          }
          case ReadOutcome.Vanished ignored -> {
            requireAttemptLeft(attempt, current, "it was deleted");
            current = replacementFor(historyId, current, passFrom, lastIndex);
            replaced = true;
          }
          case ReadOutcome.Failed failed -> {
            requireAttemptLeft(attempt, current, failed.cause().toString());
            reader.backOff(backoff, "read " + current.object().key());
          }
        }
      }
    }

    private void requireAttemptLeft(final int attempt, final Probed object, final String reason) {
      if (attempt >= MAX_ATTEMPTS_PER_OBJECT) {
        throw BackupLogException.storeFailure(
            "Failed to read entries from index %d of partition %d after %d attempts; last object %s could not be read because %s"
                .formatted(nextIndex, logId.partitionId(), attempt, object.object().key(), reason),
            null);
      }
    }

    /**
     * Selects the rollup to continue from: it must cover {@code passFrom} and every entry already
     * passed on, so it is searched for from the last passed entry on.
     */
    private Probed replacementFor(
        final UUID historyId, final Probed vanished, final long passFrom, final long lastIndex) {
      final long from = Math.max(passFrom, nextIndex - 1);
      try (final var listing =
          new SegmentListing(
              reader, logId, historyId, from, lastIndex, listPageSize, readsAhead())) {
        return switch (listing.select(
            from,
            candidate ->
                candidate.isRollup() && candidate.footer().indices().first() <= passFrom
                    ? opensAsProbed(logId, candidate)
                    : CandidateCheck.Rejected.INSTANCE)) {
          case Selection.Found found -> found.segment();
          case Selection.Missing missing ->
              throw noValidSegment(
                  "Segment %s was deleted while it was read, and no rollup covers the entries [%d, %d] of history %s on partition %d"
                      .formatted(
                          vanished.object().key(), passFrom, from, historyId, logId.partitionId()),
                  missing);
        };
      }
    }

    /**
     * Reads {@code object} to its end, verifying every entry, and passes on the entries from {@code
     * nextIndex} up to {@code min(object end, lastIndex)} until the target position is reached.
     * Entries {@code [passFrom, nextIndex)} were passed on by an earlier read; they are compared
     * against {@code passedDigest} before anything else is passed on.
     */
    private ReadOutcome readObject(
        final Probed object,
        final long passFrom,
        final long lastIndex,
        final MessageDigest passedDigest) {
      final String key = object.object().key();
      final var opened = reader.open(object.object(), logId);
      if (opened.isEmpty()) {
        return ReadOutcome.Vanished.INSTANCE;
      }
      final BackupSegment segment = opened.get();
      final BackupSegmentFooter footer = segment.footer();
      if (!footer.equals(object.footer())) {
        throw new BackupLogException(
            "Segment %s changed while it was read: footer %s, then %s"
                .formatted(key, object.footer(), footer));
      }
      final long passThrough = Math.min(footer.indices().last(), lastIndex);
      // entries [passFrom, nextIndex) were passed on from an earlier read and must be replayed
      Replay replay =
          nextIndex > passFrom
              ? new Replay(passFrom, nextIndex, currentDigest(passedDigest), newDigest())
              : null;
      final var verifier = new BackupSegmentVerifier(footer);
      try {
        final var body = reader.store().openRange(key, 0, footer.bodyLength());
        if (body.isEmpty()) {
          return ReadOutcome.Vanished.INSTANCE;
        }
        try (final var stream = body.get();
            final var entries = BackupSegment.openEntries(stream, footer)) {
          for (BackupSegmentEntryView entry; (entry = entries.next()) != null; ) {
            verifier.verify(entry);
            final long index = entry.index();
            if (index < passFrom) {
              continue;
            }
            if (replay != null) {
              if (index < replay.untilIndex()) {
                update(replay.digest(), entry);
                continue;
              }
              replay.requireSame(key);
              replay = null;
            }
            if (!targetReached && index <= passThrough) {
              pass(entry, verifier, passedDigest);
            }
          }
        }
        if (replay != null) {
          replay.requireSame(key);
        }
        verifier.verifyComplete();
        return ReadOutcome.Complete.INSTANCE;
      } catch (final ConsumerFailure e) {
        throw e.consumerError;
      } catch (final BackupLogException e) {
        throw e;
      } catch (final IOException | RuntimeException e) {
        if (Thread.currentThread().isInterrupted()) {
          throw BackupLogException.storeFailure("Interrupted while reading segment " + key, e);
        }
        // the body stream is closed here, so looking the object up cannot wait for its permit
        if (!reader.exists(key)) {
          return ReadOutcome.Vanished.INSTANCE;
        }
        if (e instanceof BackupSegmentException || !RetryingObjectReader.isTransient(e)) {
          throw new BackupLogException("Segment %s is corrupt or unreadable".formatted(key), e);
        }
        return new ReadOutcome.Failed(e);
      }
    }

    private void pass(
        final BackupSegmentEntryView entry,
        final BackupSegmentVerifier verifier,
        final MessageDigest passedDigest) {
      final boolean hasRecords = entry.asqn() >= 0;
      if (!hasRecords && lastPassedPosition < 0) {
        // records verified in the skipped part of this object tell where the next object continues
        lastPassedPosition = verifier.lastPosition();
      }
      // objects are verified one at a time, so only here can a gap between two objects show up
      if (hasRecords && lastPassedPosition >= 0 && entry.asqn() != lastPassedPosition + 1) {
        throw new BackupLogException(
            "Expected consecutive record positions on partition %d, but entry %d starts at position %d after position %d"
                .formatted(logId.partitionId(), entry.index(), entry.asqn(), lastPassedPosition));
      }
      // the verifier decoded the entry's records, so its last position is the entry's last record
      final long entryLastPosition = verifier.lastPosition();
      if (hasRecords && untilPosition != NO_TARGET_POSITION && entryLastPosition > untilPosition) {
        throw new BackupLogException(
            "Expected a record at position %d on partition %d to end an entry, but entry %d holds positions %d to %d after position %d"
                .formatted(
                    untilPosition,
                    logId.partitionId(),
                    entry.index(),
                    entry.asqn(),
                    entryLastPosition,
                    lastPassedPosition));
      }
      try {
        consumer.accept(entry);
      } catch (final RuntimeException e) {
        throw new ConsumerFailure(e);
      }
      update(passedDigest, entry);
      nextIndex = entry.index() + 1;
      if (hasRecords) {
        lastPassedPosition = entryLastPosition;
        targetReached = lastPassedPosition == untilPosition;
      }
    }

    /** Digests the entry's serialized record, which encodes its index, ASQN, and data. */
    private void update(final MessageDigest digest, final BackupSegmentEntryView entry) {
      final DirectBuffer bytes = entry.serializedRecord();
      final int length = bytes.capacity();
      for (int offset = 0; offset < length; offset += digestChunk.length) {
        final int chunk = Math.min(digestChunk.length, length - offset);
        bytes.getBytes(offset, digestChunk, 0, chunk);
        digest.update(digestChunk, 0, chunk);
      }
    }

    private BackupLogException missingEntry(final UUID historyId, final Selection.Missing missing) {
      final var nextAvailable = missing.nextAvailable();
      if (nextAvailable == null && untilPosition != NO_TARGET_POSITION) {
        return noValidSegment(
            "Expected a record at position %d in history %s on partition %d, but the log ends before index %d"
                .formatted(untilPosition, historyId, logId.partitionId(), nextIndex),
            missing);
      }
      final String next =
          nextAvailable == null
              ? "no later segment exists"
              : "the next segment %s starts at index %d"
                  .formatted(
                      nextAvailable.object().key(), nextAvailable.footer().indices().first());
      return noValidSegment(
          "Missing entry %d of history %s on partition %d: %s"
              .formatted(nextIndex, historyId, logId.partitionId(), next),
          missing);
    }

    /** Names why the first invalid object was ignored, as it may have held the missing entries. */
    private static BackupLogException noValidSegment(
        final String message, final Selection.Missing missing) {
      return withIgnoredInvalid(message, missing.firstInvalid());
    }
  }

  /**
   * What a backward walk reduced the objects it found to: the earliest object of the gap-free run
   * ending where it started, which {@code reachedTarget} tells is the target the walk looked for,
   * or none if no valid object holds where it started. {@code ignoredInvalid} tells why an invalid
   * object was ignored at the gap the run starts after, if it does.
   */
  private record BackwardCoverage(
      @Nullable BackupSegmentFooter earliest,
      boolean reachedTarget,
      @Nullable BackupLogException ignoredInvalid) {}

  /**
   * Entries {@code [fromIndex, untilIndex)} read again from another object, which must digest to
   * {@code expected}, the digest of the same entries as they were passed on.
   */
  private record Replay(long fromIndex, long untilIndex, byte[] expected, MessageDigest digest) {

    private void requireSame(final String key) {
      if (!MessageDigest.isEqual(expected, digest.digest())) {
        throw new BackupLogException(
            "Segment %s holds different entries [%d, %d] than the deleted segment they were already passed on from"
                .formatted(key, fromIndex, untilIndex - 1));
      }
    }
  }

  /** An uploaded {@code .seg} object and its footer, which matches its key. */
  public record UploadedSegment(String key, BackupSegmentFooter footer) {
    public UploadedSegment {
      Objects.requireNonNull(key, "key");
      Objects.requireNonNull(footer, "footer");
    }
  }

  /** The outcome of probing one listed segment. */
  private sealed interface SegmentProbe {

    /** The footer matches the segment's key, and its metadata was verified if probed with it. */
    record Valid(BackupSegmentFooter footer) implements SegmentProbe {}
  }

  /** The outcome of probing listed segments for the newest valid one holding records. */
  private sealed interface LatestProbe {

    /**
     * Supersedes {@code later}, the outcome of probing later segments, by {@code earlier}, the
     * outcome of every segment before them, if the later segments hold no records or their failure
     * is superseded by the earlier ones.
     */
    static Resolved resolve(final LatestProbe later, final Resolved earlier) {
      return switch (later) {
        case NoRecords ignored -> earlier;
        case final Resolved resolved -> resolved;
        case final Unresolved unresolved when unresolved.reachIndex() < 1 -> NoRecords.INSTANCE;
        case final Unresolved unresolved ->
            earlier instanceof final WithRecords found
                    && found.segment().key().lastIndex() >= unresolved.reachIndex()
                ? found
                : unresolved.failure();
      };
    }

    /** An outcome that needs no earlier segments to be probed. */
    sealed interface Resolved extends LatestProbe {}

    /** A segment that may hold the latest records could not be read. */
    sealed interface Unread extends Resolved, SegmentProbe {}

    /**
     * {@code segment} is valid and holds records up to {@code footer}'s last position, and no later
     * probed segment holds any.
     */
    record WithRecords(Listed segment, BackupSegmentFooter footer) implements Resolved {}

    /** No probed segment holds records. */
    enum NoRecords implements Resolved {
      INSTANCE
    }

    /** The segment {@code key}, which may hold the latest records, was deleted before probing. */
    record Vanished(String key) implements Unread {}

    /** A segment that may hold the latest records is corrupt, or could not be read. */
    record Failed(BackupLogException error) implements Unread {}

    /**
     * Probing failed with {@code failure}, and valid segments without records hold every entry
     * after {@code reachIndex} through the unread segment's last index: an earlier valid segment
     * holding records that ends at or after {@code reachIndex} supersedes the failure. If {@code
     * reachIndex} is 0, every entry from index 1 on was shown to hold no records.
     */
    record Unresolved(Unread failure, long reachIndex) implements LatestProbe {

      Unresolved coveredFrom(final long firstIndex) {
        return new Unresolved(failure, Math.min(reachIndex, firstIndex - 1));
      }
    }
  }

  /** The outcome of reading one object. */
  private sealed interface ReadOutcome {

    /** Read to the end and verified. */
    enum Complete implements ReadOutcome {
      INSTANCE
    }

    /** Deleted before or while it was read. */
    enum Vanished implements ReadOutcome {
      INSTANCE
    }

    /** Failed transiently; reading it again may succeed. */
    record Failed(Exception cause) implements ReadOutcome {}
  }

  /** Carries an exception thrown by the caller's consumer past the store failure handling. */
  private static final class ConsumerFailure extends RuntimeException {
    private final RuntimeException consumerError;

    private ConsumerFailure(final RuntimeException consumerError) {
      super(consumerError);
      this.consumerError = consumerError;
    }
  }
}
