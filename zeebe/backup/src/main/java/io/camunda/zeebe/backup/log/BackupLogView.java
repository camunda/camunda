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
import java.util.function.Function;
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
    final Map<UUID, HistoryManifest> manifests = new HashMap<>();
    resolveLineage(logId, historyId, Long.MAX_VALUE, manifests::put);
    try {
      return snapshotArchive.newestComplete(
          logId,
          manifest ->
              manifest.isBefore(checkpointPosition) && isOnLineage(manifest, historyId, manifests));
    } catch (final UncheckedIOException e) {
      // the archive's store retries listing and reading, so only parsing a manifest can fail here
      throw new BackupLogException(
          "Cannot select a snapshot of partition %d: %s"
              .formatted(logId.partitionId(), e.getMessage()),
          e);
    }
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
   * to be uploaded, such as a snapshot index; if no object at or after the hint holds records, or
   * only an object ending before it could supersede an invalid one, the whole history is listed.
   * Pass {@code 0} to list the whole history.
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
    Objects.requireNonNull(logId, "logId");
    Objects.requireNonNull(historyId, "historyId");
    if (startAfterIndexHint < 0) {
      throw new IllegalArgumentException(
          "Expected a non-negative index hint, but got " + startAfterIndexHint);
    }
    final String hintCursor = SegmentListing.startAfter(logId, historyId, startAfterIndexHint);
    if (hintCursor != null) {
      final var fromHint = latestCoveredPosition(logId, historyId, hintCursor);
      if (fromHint.isPresent()) {
        return fromHint;
      }
    }
    return latestCoveredPosition(logId, historyId, null);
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
    long end = toIndex;
    long windowLength = 1;
    while (end >= 1) {
      final long windowStart = Math.max(1, end - windowLength + 1);
      final var window = runEndingAt(logId, historyId, windowStart, end);
      if (window.isEmpty()) {
        break;
      }
      covering.addAll(0, window);
      for (int i = window.size() - 1; i >= 0; i--) {
        if (window
            .get(i)
            .footer()
            .positions()
            .filter(held -> held.first() <= position)
            .isPresent()) {
          return List.copyOf(covering.subList(i, covering.size()));
        }
      }
      final long coveredFrom = window.getFirst().footer().indices().first();
      if (coveredFrom > windowStart) {
        // the window has a gap right before the objects found
        break;
      }
      windowLength = toIndex - coveredFrom + 1;
      end = coveredFrom - 1;
    }
    return List.copyOf(covering);
  }

  /**
   * Returns the gap-free objects holding {@code [start, end]}, or, if there is a gap, those holding
   * the entries after the last gap through {@code end}; empty if no valid object holds {@code end}.
   */
  private List<UploadedSegment> runEndingAt(
      final LogId logId, final UUID historyId, final long start, final long end) {
    var listing = coverageListing(logId, historyId, start, end);
    try {
      final List<UploadedSegment> run = new ArrayList<>();
      for (long next = start; next <= end; ) {
        switch (listing.select(next, candidate -> opensAsProbed(logId, candidate))) {
          case Selection.Found found -> {
            final var footer = found.segment().footer();
            run.add(new UploadedSegment(found.segment().object().key(), footer));
            next = footer.indices().last() + 1;
          }
          case Selection.Missing missing -> {
            // the listing examined every later object, so continue with a new one from where the
            // last run their footers cover starts, past every earlier gap
            next = missing.lastRunFrom();
            run.clear();
            listing.close();
            if (next > end) {
              return List.of();
            }
            listing = coverageListing(logId, historyId, next, end);
          }
        }
      }
      return run;
    } finally {
      listing.close();
    }
  }

  private SegmentListing coverageListing(
      final LogId logId, final UUID historyId, final long fromIndex, final long toIndex) {
    return new SegmentListing(
        reader, logId, historyId, fromIndex, toIndex, listPageSize, true, true);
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
   * Lists the history once, front to back, probing each page as it is listed and holding only the
   * outcome of the pages before it, then reads the latest position from the newest valid segment
   * holding records. Returns empty if no listed segment holds records, or if only a segment ending
   * before {@code startAfter} could supersede an invalid one. Listed again from the start if a
   * segment that may hold the latest records is deleted before it is read, as a rollup replacing it
   * may then be listed.
   */
  private OptionalLong latestCoveredPosition(
      final LogId logId, final UUID historyId, final @Nullable String startAfter) {
    for (int attempt = 1; ; attempt++) {
      final String vanishedKey;
      switch (latestWithRecords(logId, historyId, startAfter)) {
        case LatestProbe.NoRecords ignored -> {
          return OptionalLong.empty();
        }
        case final LatestProbe.WithRecords latest -> {
          return OptionalLong.of(latest.footer().positions().orElseThrow().last());
        }
        case final LatestProbe.Unsuperseded unsuperseded -> {
          if (startAfter != null && !unsuperseded.recordsListed()) {
            // a valid segment holding records that ends before the listing may supersede it
            return OptionalLong.empty();
          }
          switch (unsuperseded.failure()) {
            case final SegmentProbe.Failed failed -> throw failed.error();
            case final SegmentProbe.Vanished vanished -> vanishedKey = vanished.key();
          }
        }
      }
      if (attempt >= MAX_ATTEMPTS_PER_OBJECT) {
        throw new BackupLogException(
            "Failed to read the latest position of history %s on partition %d after %d attempts; segment %s was deleted"
                .formatted(historyId, logId.partitionId(), attempt, vanishedKey));
      }
    }
  }

  /**
   * Probes each listed page as it is listed and folds the outcomes into a {@link LatestScan}, so
   * memory does not grow with the number of pages, even if many segments end at the same index.
   */
  private LatestProbe latestWithRecords(
      final LogId logId, final UUID historyId, final @Nullable String startAfter) {
    final String prefix = logId.segmentsPrefix(historyId);
    final var scan = new LatestScan();
    String cursor = startAfter;
    while (true) {
      final var page = reader.list(prefix, cursor, listPageSize);
      if (page.isEmpty()) {
        break;
      }
      scan.addPage(
          SegmentListing.matching(page, logId, historyId),
          segment -> probe(segment, logId, historyId));
      if (page.size() < listPageSize) {
        break;
      }
      cursor = page.getLast().key();
    }
    return scan.outcome();
  }

  /**
   * Reads the footer of {@code segment}, then opens it with its metadata verified, even if it holds
   * no records, as it may then supersede an invalid segment.
   */
  private SegmentProbe probe(final Listed segment, final LogId logId, final UUID historyId) {
    final String key = segment.object().key();
    try {
      final var footer = reader.footer(segment.object()).footer();
      if (footer.isEmpty()) {
        return new SegmentProbe.Vanished(key);
      }
      SegmentListing.requireMatchingFooter(segment, footer.get(), historyId);
      return switch (reader.openSegment(segment.object(), logId)) {
        case final SegmentOutcome.Opened opened ->
            new SegmentProbe.Valid(
                SegmentListing.requireMatchingFooter(
                    segment, opened.segment().footer(), historyId));
        case SegmentOutcome.Vanished ignored -> new SegmentProbe.Vanished(key);
        case final SegmentOutcome.Invalid invalid -> new SegmentProbe.Failed(invalid.error());
      };
    } catch (final BackupLogException e) {
      if (Thread.currentThread().isInterrupted()) {
        throw e;
      }
      return new SegmentProbe.Failed(e);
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
          reader, logId, historyId, nextIndex, lastIndex, listPageSize, readsAhead(), false);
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
        throw new BackupLogException(
            "Failed to read entries from index %d of partition %d after %d attempts; last object %s could not be read because %s"
                .formatted(nextIndex, logId.partitionId(), attempt, object.object().key(), reason));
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
              reader, logId, historyId, from, lastIndex, listPageSize, readsAhead(), false)) {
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
          throw new BackupLogException("Interrupted while reading segment " + key, e);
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
      final var invalid = missing.firstInvalid();
      return invalid == null
          ? new BackupLogException(message)
          : new BackupLogException(
              message + "; ignored an invalid segment: " + invalid.getMessage(), invalid);
    }
  }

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

    /** The footer matches the segment's key, and its metadata was verified. */
    record Valid(BackupSegmentFooter footer) implements SegmentProbe {

      boolean holdsRecords() {
        return footer.positions().isPresent();
      }
    }

    /** The segment, which may hold the latest records, could not be read. */
    sealed interface Unread extends SegmentProbe {}

    /** The segment {@code key} was deleted before it was probed. */
    record Vanished(String key) implements Unread {}

    /** The segment is corrupt, belongs to another log, or could not be read. */
    record Failed(BackupLogException error) implements Unread {}
  }

  /** The outcome of listing a history for its newest valid segment holding records. */
  private sealed interface LatestProbe {

    /**
     * {@code segment} is valid and holds records up to {@code footer}'s last position, and every
     * later segment holds none or is superseded by it.
     */
    record WithRecords(Listed segment, BackupSegmentFooter footer) implements LatestProbe {}

    /** No listed segment holds records, and every one that could not be read is superseded. */
    enum NoRecords implements LatestProbe {
      INSTANCE
    }

    /**
     * Probing failed with {@code failure} for a segment that may hold later records than every
     * valid listed one. If no valid listed segment holds records, as {@code recordsListed} tells, a
     * valid segment ending before the listing started may still supersede it.
     */
    record Unsuperseded(SegmentProbe.Unread failure, boolean recordsListed)
        implements LatestProbe {}
  }

  /**
   * Folds the probed segments of one listing of a history, in order of their last index, into the
   * newest valid segment holding records, the run of valid segments without records right after it,
   * and the latest segment after it that could not be read. Such a segment may hold the latest
   * records, so its failure is only superseded if valid segments without records hold every entry
   * after the newest valid segment holding records through its last index, or, if there is none,
   * every entry from index 1 on. Holds no other segments: a valid segment without records starting
   * after a gap in the run only matters if a later one fills the gap, which, ending at or after it,
   * then reaches at least as far. Used once per listing and discarded.
   */
  private static final class LatestScan {

    private LatestProbe.@Nullable WithRecords newest;

    /**
     * The last index through which valid segments without records hold every entry after {@link
     * #newest}, or from index 1 on if there is none.
     */
    private long coveredThrough;

    private SegmentProbe.@Nullable Unread latestUnread;
    private long latestUnreadIndex;

    /**
     * Probes the segments of {@code page}, which are ordered by last index, from its end back to
     * its newest valid segment holding records, which supersedes every segment before it, then adds
     * the probed outcomes in order.
     */
    void addPage(final List<Listed> page, final Function<Listed, SegmentProbe> probe) {
      final var probes = new SegmentProbe[page.size()];
      int from = page.size();
      while (from > 0) {
        from--;
        probes[from] = probe.apply(page.get(from));
        if (probes[from] instanceof final SegmentProbe.Valid valid && valid.holdsRecords()) {
          break;
        }
      }
      for (int i = from; i < page.size(); i++) {
        add(page.get(i), probes[i]);
      }
    }

    private void add(final Listed segment, final SegmentProbe probe) {
      switch (probe) {
        case final SegmentProbe.Valid valid when valid.holdsRecords() -> {
          newest = new LatestProbe.WithRecords(segment, valid.footer());
          coveredThrough = valid.footer().indices().last();
          latestUnread = null;
        }
        case final SegmentProbe.Valid valid -> {
          final var indices = valid.footer().indices();
          if (indices.first() <= coveredThrough + 1) {
            coveredThrough = Math.max(coveredThrough, indices.last());
          }
        }
        case final SegmentProbe.Unread unread -> {
          final long lastIndex = segment.key().lastIndex();
          if (lastIndex > coveredThrough) {
            latestUnread = unread;
            latestUnreadIndex = lastIndex;
          }
        }
      }
    }

    LatestProbe outcome() {
      final var found = newest;
      final var unread = latestUnread;
      if (unread != null && coveredThrough < latestUnreadIndex) {
        return new LatestProbe.Unsuperseded(unread, found != null);
      }
      return found != null ? found : LatestProbe.NoRecords.INSTANCE;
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
