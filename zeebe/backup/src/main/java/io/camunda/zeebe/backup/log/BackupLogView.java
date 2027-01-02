/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.log.RetryingObjectReader.Sleeper;
import io.camunda.zeebe.backup.log.SegmentListing.Selection;
import io.camunda.zeebe.backup.log.SegmentProber.Listed;
import io.camunda.zeebe.backup.log.SegmentProber.PendingProbe;
import io.camunda.zeebe.backup.log.SegmentProber.Probe;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryView;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentVerifier;
import io.camunda.zeebe.backup.segment.HistoryLineage;
import io.camunda.zeebe.backup.segment.HistoryLineage.Stretch;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.ManifestCodec;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import java.io.IOException;
import java.util.ArrayDeque;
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
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Read-only view of the streaming backup log of a partition stored in an {@link ObjectStore}:
 * resolves history lineages, selects the snapshot to restore, streams verified journal entries
 * across history forks, and finds the uploaded objects covering an index range of one history.
 *
 * <p>Every object is first probed with one tail read verifying its footer, metadata, and {@link
 * LogId} (see {@link SegmentProber}); objects failing it are ignored in favor of other valid
 * objects. Streamed objects are read to their end and verified entry by entry with {@link
 * BackupSegmentVerifier}. Entries are passed on before their object is fully verified, so callers
 * must discard everything they received when a stream method throws.
 *
 * <p>All methods block on store I/O and must not run on actor threads. Transient store failures are
 * retried with backoff; every other failure throws {@link BackupLogException}. Instances are
 * stateless and thread-safe.
 */
public final class BackupLogView {

  static final int DEFAULT_LIST_PAGE_SIZE = 1_000;

  private static final Logger LOG = LoggerFactory.getLogger(BackupLogView.class);
  private static final long NO_TARGET_POSITION = -1;
  private static final long NO_POSITION = -1;

  private final RetryingObjectReader reader;
  private final SegmentProber prober;
  private final SnapshotArchive snapshotArchive;
  private final int listPageSize;

  /** Creates a view probing segment tails on a new virtual thread each. */
  public BackupLogView(final ObjectStore objectStore) {
    this(objectStore, Thread::startVirtualThread);
  }

  /**
   * Creates a view probing segment tails in parallel on {@code tailExecutor}. A probe the executor
   * has not started when it is needed runs on the calling thread, so a bounded executor shared with
   * the caller never deadlocks it.
   */
  public BackupLogView(final ObjectStore objectStore, final Executor tailExecutor) {
    this(objectStore, DEFAULT_LIST_PAGE_SIZE, tailExecutor, Thread::sleep);
  }

  BackupLogView(
      final ObjectStore objectStore,
      final int listPageSize,
      final Executor tailExecutor,
      final Sleeper sleeper) {
    if (listPageSize <= 0) {
      throw new IllegalArgumentException("Expected a positive page size, but got " + listPageSize);
    }
    reader = new RetryingObjectReader(objectStore, sleeper);
    prober = new SegmentProber(reader, tailExecutor);
    snapshotArchive = new SnapshotArchive(objectStore);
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

  /**
   * Selects the newest complete archived snapshot preceding {@code checkpointPosition} (see {@link
   * SnapshotManifest#isBefore}) that lies on the lineage of {@code historyId}, as {@link
   * #snapshotsOnLineage} tells.
   *
   * @throws BackupLogException if the lineage cannot be resolved, or reading the archived snapshots
   *     fails
   */
  public Optional<SnapshotManifest> selectSnapshot(
      final LogId logId, final UUID historyId, final long checkpointPosition) {
    final Predicate<SnapshotManifest> onLineage = snapshotsOnLineage(logId, historyId);
    try {
      return snapshotArchive.newestComplete(
          logId, manifest -> manifest.isBefore(checkpointPosition) && onLineage.test(manifest));
    } catch (final RuntimeException e) {
      throw new BackupLogException(
          "Cannot select a snapshot of partition %d: %s"
              .formatted(logId.partitionId(), e.getMessage()),
          e);
    }
  }

  /**
   * Resolves the lineage of {@code historyId} once and returns whether a snapshot lies on it: it is
   * tagged with {@code historyId} or an ancestor, or untagged and treated as one of the root, and
   * its index is at or before the fork index of every descendant of that history, while its
   * processed, last follow-up event, and maximum exported positions are at or before every such
   * fork position, as a snapshot may hold state from records a fork abandoned.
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
              null,
              NO_POSITION);
      final var earliest = coverage.earliest();
      if (earliest == null) {
        throw missingWalkedEntry(
            logId, current.historyId(), position, maxIndex, index, coverage.ignoredInvalid());
      }
      // entries up to the fork index belong to the parent's stretch, even if an object holds them
      final long earliestIndex = Math.max(earliest.indices().first(), stretchStart);
      if (coverage.reachedTarget()) {
        return earliestIndex;
      }
      if (earliestIndex > stretchStart) {
        throw missingWalkedEntry(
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

  private static BackupLogException missingWalkedEntry(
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
        newListing(logId, current.historyId(), firstAfter, current.throughIndex())) {
      for (long next = firstAfter; next <= current.throughIndex(); ) {
        if (!(listing.select(next) instanceof final Selection.Found found)) {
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
   * forks. The view passed to {@code consumer} is only valid during the call.
   *
   * @throws BackupLogException if the log is corrupt, has a gap, skips {@code untilPosition}, holds
   *     it in an entry with later records, or ends before it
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
   * the lineage across forks. The view passed to {@code consumer} is only valid during the call.
   *
   * @throws BackupLogException if the log is corrupt or does not hold every requested entry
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
   * to be uploaded; if nothing from there holds records, the whole history is listed. An invalid or
   * unreadable segment is ignored if a valid segment holding records ends at or after its last
   * index, such as a sibling with the same last index.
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
   * @throws BackupLogException if a segment that may hold the latest records is invalid or cannot
   *     be read, and no valid segment supersedes it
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
   * Streams counted, time-stamped markers whose CREATED events fall in the inclusive index range of
   * this history alone. Like {@link #segmentsCovering}, this checks tail coverage, not restore
   * eligibility or body integrity. For objects without a complete index, the scan verifies the
   * segment but skips individual records whose metadata or checkpoint value it cannot decode.
   * Discard all results if the call fails.
   */
  public void streamMarkers(
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long toIndex,
      final Consumer<MarkerIndex.Marker> consumer) {
    Objects.requireNonNull(consumer, "consumer");
    validateIndexRange(fromIndex, toIndex);
    try (final var listing = newListing(logId, historyId, fromIndex, toIndex)) {
      for (long next = fromIndex; ; ) {
        final var object =
            switch (listing.select(next)) {
              case final Selection.Found found -> found.segment();
              case final Selection.Missing missing ->
                  throw withIgnoredInvalid(
                      "Missing marker coverage at index %d in history %s on partition %d"
                          .formatted(next, historyId, logId.partitionId()),
                      missing.firstInvalid());
            };
        final long end = Math.min(toIndex, object.footer().indices().last());
        final var markers = MarkerIndex.read(object.segment(), next, end);
        if (markers.isPresent()) {
          markers.get().forEach(consumer);
        } else {
          LOG.debug(
              "Scanning segment {} for markers because the marker index is missing or invalid",
              object.listed().object().key());
          new LogStream(logId, next, NO_TARGET_POSITION, MarkerIndex.scan(consumer))
              .streamObject(object, end);
        }
        if (end == toIndex) {
          return;
        }
        next = end + 1;
      }
    }
  }

  /**
   * Returns the uploaded objects of {@code historyId} alone that together hold every entry of
   * {@code [fromIndex, toIndex]}, in index order, or empty if no valid object holds one of them;
   * see {@link SegmentListing#select} for which object is chosen. Only object tails are read, so
   * this proves that the range was uploaded without a gap, not that the objects' bodies are intact.
   *
   * @throws BackupLogException if the store keeps failing
   */
  public Optional<List<UploadedSegment>> segmentsCovering(
      final LogId logId, final UUID historyId, final long fromIndex, final long toIndex) {
    final List<UploadedSegment> segments = new ArrayList<>();
    return forEachSegmentCovering(logId, historyId, fromIndex, toIndex, segments::add)
        ? Optional.of(List.copyOf(segments))
        : Optional.empty();
  }

  /**
   * Visits the objects selected by {@link #segmentsCovering} without retaining the whole range.
   * Returns false at the first gap; the consumer may already have seen a partial range.
   */
  public boolean forEachSegmentCovering(
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long toIndex,
      final Consumer<UploadedSegment> consumer) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    validateIndexRange(fromIndex, toIndex);
    try (final var listing = newListing(logId, historyId, fromIndex, toIndex)) {
      for (long next = fromIndex; next <= toIndex; ) {
        if (!(listing.select(next) instanceof final Selection.Found found)) {
          return false;
        }
        consumer.accept(found.segment().uploaded());
        next = found.segment().footer().indices().last() + 1;
      }
      return true;
    }
  }

  /**
   * Returns the uploaded objects of {@code historyId} alone that hold every entry from some index
   * through {@code toIndex} without a gap, in index order: back to the latest object holding a
   * record at or before {@code position}, or else back to index 1 or to the first index after a
   * gap. Returns an empty list if no valid object holds {@code toIndex}. The history is walked back
   * in windows doubling in length, so finding {@code n} entries takes {@code O(log n)} listings.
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
    walkBack(logId, historyId, 1, toIndex, holdsRecordAtOrBefore(position), covering, NO_POSITION);
    return List.copyOf(covering);
  }

  /**
   * Returns whether the uploaded objects of {@code historyId} alone hold every entry without a gap
   * from one holding a record at or before {@code position} through {@code toIndex}, walking back
   * like {@link #segmentsCoveringBackTo} but no further than {@code fromIndex}, such as a
   * snapshot's index, so a log of many days is not walked down to index 1, and whether the records
   * of each object holding any continue at the position right after the last record of the object
   * holding records before it (see {@link #continues}), however many objects without records lie in
   * between. Only the earliest object found is kept on a gap-free walk. At a possible gap the
   * listing retains up to {@value SegmentListing#MAX_CACHED_PROBES} later keys with footers or
   * errors per window, then re-lists any overflow as needed. Returns false if no valid object holds
   * {@code toIndex}, or the walk reaches {@code fromIndex}, a gap, or a skipped record position
   * first.
   *
   * @throws BackupLogException if the store keeps failing, or an invalid object was ignored where
   *     the walk reaches a gap, as it may have held the missing entries
   */
  public boolean hasContiguousCoverageBackTo(
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long toIndex,
      final long position) {
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    validateIndexRange(fromIndex, toIndex);
    final var coverage =
        walkBack(
            logId, historyId, fromIndex, toIndex, holdsRecordAtOrBefore(position), null, position);
    if (coverage.reachedTarget()) {
      return true;
    }
    final var ignoredInvalid = coverage.ignoredInvalid();
    if (ignoredInvalid != null) {
      final var earliest = coverage.earliest();
      final long missingIndex = earliest == null ? toIndex : earliest.indices().first() - 1;
      throw missingWalkedEntry(logId, historyId, position, toIndex, missingIndex, ignoredInvalid);
    }
    return false;
  }

  /**
   * Returns the last record position of the uploaded objects of {@code historyId} alone that hold
   * every entry without a gap, and records at consecutive positions, from one holding a record at
   * or before {@code anchorPosition}, as {@link #hasContiguousCoverageBackTo} walks back to, onward
   * up to {@code maxIndex}, if that position is past {@code anchorPosition}. So for a log missing
   * entries or record positions after the anchor, it tells how far the log can be streamed from the
   * anchor until the first missing one. Objects are chosen and verified like by {@link
   * #segmentsCovering}.
   *
   * <p>Walks forward from {@code startIndex}, an index at or before the one holding the record at
   * {@code anchorPosition}, such as a snapshot's index, with one listing at a time. A gap or
   * skipped record position before the record at {@code anchorPosition} is passed by continuing
   * with the first object after it. Like {@link #segmentsCovering}, a gap is found by examining
   * every object listed after it, so a walk reads up to every footer through {@code maxIndex};
   * prefer {@link #hasContiguousCoverageBackTo} for a log that is likely free of gaps.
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
    // the last object holding records of the run of objects walked since the last gap, if any does
    @Nullable BackupSegmentFooter runLast = null;
    try (final var listing = newListing(logId, historyId, next, maxIndex)) {
      while (next <= maxIndex) {
        switch (listing.select(next)) {
          case final Selection.Found found -> {
            final var footer = found.segment().footer();
            final var positions = footer.positions();
            if (positions.isPresent()) {
              if (runLast != null && !continues(runLast, footer)) {
                // the run's records do not lead up to this object's records, like at a gap
                if (lastPosition(runLast) >= anchorPosition) {
                  return positionPast(lastPosition(runLast), anchorPosition);
                }
                runLast = null;
              }
              if (runLast == null && positions.get().first() > anchorPosition) {
                // the run's records start after the anchor, and so do those of every later run
                return OptionalLong.empty();
              }
              runLast = footer;
            }
            next = footer.indices().last() + 1;
          }
          case final Selection.Missing missing -> {
            final var ignoredInvalid = missing.firstInvalid();
            if (ignoredInvalid != null) {
              throw missingWalkedEntry(
                  logId, historyId, anchorPosition, maxIndex, next, ignoredInvalid);
            }
            final var nextAvailable = missing.nextAvailable();
            if (lastPosition(runLast) >= anchorPosition || nextAvailable == null) {
              return positionPast(lastPosition(runLast), anchorPosition);
            }
            // the gap precedes the anchor, so the anchor can only be held by a run after it
            runLast = null;
            next = nextAvailable.firstIndex();
          }
        }
      }
      return positionPast(lastPosition(runLast), anchorPosition);
    }
  }

  /**
   * Whether the records of {@code object} continue those of {@code before}, the last object holding
   * records before it, as far as their footers tell. The caller proves that no entry in between is
   * missing. Either positions are consecutive, or both objects hold some of the same entries, such
   * as after a leader resumed uploading from an older index, or if a rollup did not replace every
   * object yet. Then their positions must overlap too, and the object ending at the later index
   * must not end at an earlier position.
   *
   * <p>This relies on what brokers write: consecutive positions within an object and from one entry
   * to the next, and equal copies of an entry in all objects of a history. If {@code object} ends
   * at the same or a later index, it then holds the entry with the last record of {@code before}
   * too: if that came earlier, the entries both hold had no records, and {@code object} would start
   * at the next position. If it ends at an earlier index, as an object found walking back may,
   * {@code before} holds the rest of its entries. A history breaking this, such as after restoring
   * into the same store without a new history, may pass although streaming it fails, see
   * https://github.com/camunda/camunda/issues/74780.
   */
  private static boolean continues(
      final BackupSegmentFooter before, final BackupSegmentFooter object) {
    final long firstPosition = object.positions().orElseThrow().first();
    if (firstPosition == lastPosition(before) + 1) {
      return true;
    }
    return firstPosition <= lastPosition(before)
        && object.indices().first() <= before.indices().last()
        && (object.indices().last() >= before.indices().last()
            ? lastPosition(object) >= lastPosition(before)
            : lastPosition(object) <= lastPosition(before));
  }

  private static long lastPosition(final @Nullable BackupSegmentFooter footer) {
    return footer == null ? NO_POSITION : footer.positions().orElseThrow().last();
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
   * index order. If {@code anchorPosition} is not {@link #NO_POSITION}, the records of each object
   * holding any must {@linkplain #continues continue} those of the object holding records before
   * it; where they do not, the walk stops like at a gap.
   */
  private BackwardCoverage walkBack(
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long toIndex,
      final Predicate<BackupSegmentFooter> isTarget,
      final @Nullable List<UploadedSegment> collected,
      final long anchorPosition) {
    @Nullable BackupSegmentFooter earliest = null;
    // the first object holding records of those found so far, if any does
    @Nullable BackupSegmentFooter foundFirst = null;
    long end = toIndex;
    long windowLength = 1;
    while (end >= fromIndex) {
      final long windowStart = Math.max(fromIndex, end - windowLength + 1);
      final List<UploadedSegment> windowObjects = new ArrayList<>();
      final var run =
          runEndingAt(
              logId,
              historyId,
              windowStart,
              end,
              isTarget,
              collected == null ? null : windowObjects,
              anchorPosition);
      final var window = run.coverage();
      final var windowEarliest = window.earliest();
      if (windowEarliest == null) {
        return new BackwardCoverage(earliest, false, window.ignoredInvalid());
      }
      if (anchorPosition != NO_POSITION
          && run.last() != null
          && foundFirst != null
          && !continues(run.last(), foundFirst)) {
        // the window's records do not lead up to those found after it, like at a gap
        return new BackwardCoverage(earliest, false, null);
      }
      if (collected != null) {
        collected.addAll(0, windowObjects);
      }
      if (window.reachedTarget() || windowEarliest.indices().first() > windowStart) {
        // the window holds the target, or has a gap right before the objects found
        return window;
      }
      earliest = windowEarliest;
      if (run.first() != null) {
        foundFirst = run.first();
      }
      windowLength = toIndex - earliest.indices().first() + 1;
      end = earliest.indices().first() - 1;
    }
    return new BackwardCoverage(earliest, false, null);
  }

  /**
   * Reduces the gap-free objects holding {@code [start, end]}, or, if there is a gap, those holding
   * the entries after the last gap through {@code end}, to the latest one {@code isTarget} accepts,
   * or else to the first one; no earliest object if no valid object holds {@code end}. If {@code
   * kept} is given, the objects from the one reduced to on are added to it in index order. If
   * {@code anchorPosition} is not {@link #NO_POSITION}, an object whose records do not {@linkplain
   * #continues continue} those of the run before it starts a new run, like after a gap. Once an
   * object holding the anchor was found, no later run is reduced to another one, as it can only
   * repeat that position.
   */
  private WindowRun runEndingAt(
      final LogId logId,
      final UUID historyId,
      final long start,
      final long end,
      final Predicate<BackupSegmentFooter> isTarget,
      final @Nullable List<UploadedSegment> kept,
      final long anchorPosition) {
    long from = start;
    boolean anchorFound = false;
    @Nullable BackupLogException ignoredInvalid = null;
    try (final var listing = newListing(logId, historyId, start, end)) {
      while (true) {
        @Nullable BackupSegmentFooter runStart = null;
        @Nullable BackupSegmentFooter latestTarget = null;
        Selection.@Nullable Missing missing = null;
        @Nullable BackupSegmentFooter runFirst = null;
        @Nullable BackupSegmentFooter runLast = null;
        for (long next = from; missing == null && next <= end; ) {
          switch (listing.select(next)) {
            case final Selection.Found found -> {
              final var footer = found.segment().footer();
              final var positions = footer.positions();
              if (anchorPosition != NO_POSITION
                  && positions.isPresent()
                  && runLast != null
                  && !continues(runLast, footer)) {
                // the run's records do not lead up to this object's records, so it starts a new run
                runStart = null;
                latestTarget = null;
                ignoredInvalid = null;
                runFirst = null;
                if (kept != null) {
                  kept.clear();
                }
              }
              final boolean target = !anchorFound && isTarget.test(footer);
              if (runStart == null) {
                runStart = footer;
              }
              if (target) {
                latestTarget = footer;
              }
              if (positions.isPresent()) {
                if (runFirst == null) {
                  runFirst = footer;
                }
                runLast = footer;
                anchorFound |=
                    anchorPosition != NO_POSITION
                        && positions.get().first() <= anchorPosition
                        && positions.get().last() >= anchorPosition;
              }
              if (kept != null) {
                if (target) {
                  kept.clear();
                }
                kept.add(found.segment().uploaded());
              }
              next = footer.indices().last() + 1;
            }
            case final Selection.Missing gap -> missing = gap;
          }
        }
        if (missing == null) {
          final var coverage =
              latestTarget != null
                  ? new BackwardCoverage(latestTarget, true, ignoredInvalid)
                  : new BackwardCoverage(runStart, false, ignoredInvalid);
          return new WindowRun(coverage, runFirst, runLast);
        }
        // no valid object holds the missed index, so the run through end starts at or after the
        // valid object starting at the lowest index of all those ending after it
        ignoredInvalid = missing.firstInvalid();
        if (kept != null) {
          kept.clear();
        }
        final var nextAvailable = missing.nextAvailable();
        if (nextAvailable == null || nextAvailable.firstIndex() > end) {
          return new WindowRun(new BackwardCoverage(null, false, ignoredInvalid), null, null);
        }
        from = nextAvailable.firstIndex();
      }
    }
  }

  private static void validateIndexRange(final long fromIndex, final long toIndex) {
    if (fromIndex < 1 || toIndex < fromIndex) {
      throw new IllegalArgumentException(
          "Expected 1 <= fromIndex <= toIndex, but got [%d, %d]".formatted(fromIndex, toIndex));
    }
  }

  private SegmentListing newListing(
      final LogId logId, final UUID historyId, final long fromIndex, final long probeAheadThrough) {
    return new SegmentListing(
        reader, prober, logId, historyId, fromIndex, probeAheadThrough, listPageSize);
  }

  /**
   * Lists the history once, probing each page from its end back to its newest valid segment holding
   * records, which supersedes every segment before it, and returns that segment. Returns empty if
   * no listed segment holds records, or if only a segment ending before {@code startAfter} could
   * supersede an invalid one.
   */
  private Optional<UploadedSegment> latestSegmentWithRecords(
      final LogId logId, final UUID historyId, final @Nullable String startAfter) {
    final String prefix = logId.segmentsPrefix(historyId);
    Probe.@Nullable Valid newest = null;
    Probe.@Nullable Invalid unsuperseded = null;
    String cursor = startAfter;
    while (true) {
      final var page = reader.list(prefix, cursor, listPageSize);
      if (page.isEmpty()) {
        break;
      }
      for (final Probe probe :
          probeBackToRecords(SegmentListing.matching(page, logId, historyId), logId)) {
        switch (probe) {
          case final Probe.Valid valid when valid.footer().positions().isPresent() -> {
            newest = valid;
            unsuperseded = null;
          }
          case final Probe.Valid recordless -> {}
          case final Probe.Invalid invalid -> {
            if (newest == null || invalid.lastIndex() > newest.footer().indices().last()) {
              unsuperseded = invalid;
            }
          }
        }
      }
      if (page.size() < listPageSize) {
        break;
      }
      cursor = page.getLast().key();
    }
    if (unsuperseded != null && (startAfter == null || newest != null)) {
      throw unsuperseded.error();
    }
    // without records from startAfter on, a segment ending before it may supersede an invalid one
    return newest == null ? Optional.empty() : Optional.of(newest.uploaded());
  }

  /**
   * Probes {@code page} from its end back to its newest valid segment holding records: the last
   * segment alone, then up to {@value SegmentListing#MAX_PARALLEL_PROBES} at a time in parallel.
   * Returns the probes in page order. A segment that cannot be read is returned as invalid.
   */
  private List<Probe> probeBackToRecords(final List<Listed> page, final LogId logId) {
    final var probed = new ArrayDeque<Probe>();
    int end = page.size();
    while (end > 0) {
      final int from =
          Math.max(0, end - (probed.isEmpty() ? 1 : SegmentListing.MAX_PARALLEL_PROBES));
      final List<PendingProbe> batch =
          page.subList(from, end).stream().map(listed -> prober.start(listed, logId)).toList();
      try {
        for (int i = batch.size() - 1; i >= 0; i--) {
          final Probe probe = awaitReadable(batch.get(i));
          probed.addFirst(probe);
          if (probe instanceof final Probe.Valid valid && valid.footer().positions().isPresent()) {
            return List.copyOf(probed);
          }
        }
      } finally {
        batch.forEach(PendingProbe::cancel);
      }
      end = from;
    }
    return List.copyOf(probed);
  }

  /** Awaits {@code pending}, returning a segment the store keeps failing to read as invalid. */
  private static Probe awaitReadable(final PendingProbe pending) {
    try {
      return pending.await();
    } catch (final BackupLogException e) {
      if (Thread.currentThread().isInterrupted()) {
        throw e;
      }
      return new Probe.Invalid(pending.listed().key().lastIndex(), e);
    }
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

  private @Nullable HistoryManifest loadHistoryManifest(final LogId logId, final UUID historyId)
      throws IOException {
    final String key = logId.historyManifestKey(historyId);
    final var json = reader.getRange(key, 0, ManifestCodec.MAX_JSON_BYTES + 1);
    if (json.isEmpty()) {
      return null;
    }
    try {
      return HistoryManifest.fromJson(json.get());
    } catch (final IOException | RuntimeException e) {
      throw new IOException("Corrupt history manifest " + key, e);
    }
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

  /** An uploaded {@code .seg} object and its footer, which matches its key. */
  public record UploadedSegment(String key, BackupSegmentFooter footer) {
    public UploadedSegment {
      Objects.requireNonNull(key, "key");
      Objects.requireNonNull(footer, "footer");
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
        try (final var listing = newListing(logId, stretch.historyId(), nextIndex, lastIndex)) {
          while (nextIndex <= lastIndex && !targetReached) {
            switch (listing.select(nextIndex)) {
              case final Selection.Found found -> streamObject(found.segment(), lastIndex);
              case final Selection.Missing missing ->
                  throw missingEntry(stretch.historyId(), missing);
            }
          }
        }
        if (targetReached) {
          return;
        }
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

    /** Passes on {@code object}'s entries, reading it again after a transient failure. */
    private void streamObject(final Probe.Valid object, final long lastIndex) {
      final String key = object.key();
      final var backoff = RetryingObjectReader.newBackoff();
      for (int attempt = 1; ; attempt++) {
        final @Nullable Exception failure = readObject(object, lastIndex);
        if (failure == null) {
          return;
        }
        if (attempt >= RetryingObjectReader.MAX_ATTEMPTS) {
          throw BackupLogException.storeFailure(
              "Failed to read segment %s after %d attempts".formatted(key, attempt), failure);
        }
        reader.backOff(backoff, "read " + key);
      }
    }

    /**
     * Reads {@code object}'s body to its end, verifying every entry, and passes on the entries
     * {@code [nextIndex, lastIndex]} until the target position is reached. Returns the transient
     * failure that stopped reading, or {@code null} once read.
     */
    private @Nullable Exception readObject(final Probe.Valid object, final long lastIndex) {
      final String key = object.key();
      final BackupSegmentFooter footer = object.footer();
      final long passThrough = Math.min(footer.indices().last(), lastIndex);
      final var verifier = new BackupSegmentVerifier(footer);
      final var body =
          reader
              .openRange(key, 0, footer.bodyLength())
              .orElseThrow(
                  () -> new BackupLogException("Segment %s was deleted while read".formatted(key)));
      try (body;
          final var entries = BackupSegment.openEntries(body, footer)) {
        for (BackupSegmentEntryView entry; (entry = entries.next()) != null; ) {
          verifier.verify(entry);
          if (!targetReached && entry.index() >= nextIndex && entry.index() <= passThrough) {
            pass(entry, verifier);
          }
        }
        verifier.verifyComplete();
        return null;
      } catch (final ConsumerFailure e) {
        throw e.consumerError;
      } catch (final BackupLogException e) {
        throw e;
      } catch (final IOException | RuntimeException e) {
        if (Thread.currentThread().isInterrupted()) {
          throw BackupLogException.storeFailure("Interrupted while reading segment " + key, e);
        }
        if (e instanceof BackupSegmentException || !RetryingObjectReader.isTransient(e)) {
          throw new BackupLogException("Segment %s is corrupt or unreadable".formatted(key), e);
        }
        return e;
      }
    }

    private void pass(final BackupSegmentEntryView entry, final BackupSegmentVerifier verifier) {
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
            "Expected a record at position %d on partition %d to end an entry, but entry %d holds positions %d to %d"
                .formatted(
                    untilPosition,
                    logId.partitionId(),
                    entry.index(),
                    entry.asqn(),
                    entryLastPosition));
      }
      try {
        consumer.accept(entry);
      } catch (final RuntimeException e) {
        throw new ConsumerFailure(e);
      }
      nextIndex = entry.index() + 1;
      if (hasRecords) {
        lastPassedPosition = entryLastPosition;
        targetReached = lastPassedPosition == untilPosition;
      }
    }

    private BackupLogException missingEntry(final UUID historyId, final Selection.Missing missing) {
      final var nextAvailable = missing.nextAvailable();
      final String message;
      if (nextAvailable == null && untilPosition != NO_TARGET_POSITION) {
        message =
            "Expected a record at position %d in history %s on partition %d, but the log ends before index %d"
                .formatted(untilPosition, historyId, logId.partitionId(), nextIndex);
      } else {
        message =
            "Missing entry %d of history %s on partition %d: %s"
                .formatted(
                    nextIndex,
                    historyId,
                    logId.partitionId(),
                    nextAvailable == null
                        ? "no later segment exists"
                        : "the next segment %s starts at index %d"
                            .formatted(nextAvailable.key(), nextAvailable.firstIndex()));
      }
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
   * The {@link BackwardCoverage} of one window of a backward walk, with the first and last object
   * holding records of the run it found, from the run's first object on, if any does.
   */
  private record WindowRun(
      BackwardCoverage coverage,
      @Nullable BackupSegmentFooter first,
      @Nullable BackupSegmentFooter last) {}

  /** Carries an exception thrown by the caller's consumer past the store failure handling. */
  private static final class ConsumerFailure extends RuntimeException {
    private final RuntimeException consumerError;

    private ConsumerFailure(final RuntimeException consumerError) {
      super(consumerError);
      this.consumerError = consumerError;
    }
  }
}
