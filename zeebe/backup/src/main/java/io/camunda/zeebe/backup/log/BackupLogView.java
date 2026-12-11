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

  private static final long NO_TARGET_POSITION = -1;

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
   * {@code [fromIndex, toIndex]}, in index order, or empty if no valid object holds one of them;
   * see {@link SegmentListing#select} for which object is chosen. Only object tails are read, so
   * this proves that the range was uploaded without a gap, not that the objects' bodies are intact.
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
    try (final var listing = newListing(logId, historyId, fromIndex, toIndex)) {
      final List<UploadedSegment> segments = new ArrayList<>();
      for (long next = fromIndex; next <= toIndex; ) {
        if (!(listing.select(next) instanceof final Selection.Found found)) {
          return Optional.empty();
        }
        segments.add(found.segment().uploaded());
        next = found.segment().footer().indices().last() + 1;
      }
      return Optional.of(List.copyOf(segments));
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
        if (window.get(i).footer().positions().filter(p -> p.first() <= position).isPresent()) {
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
    long from = start;
    while (true) {
      try (final var listing = newListing(logId, historyId, from, end)) {
        final List<UploadedSegment> run = new ArrayList<>();
        Selection.@Nullable Missing missing = null;
        for (long next = from; missing == null && next <= end; ) {
          switch (listing.select(next)) {
            case final Selection.Found found -> {
              run.add(found.segment().uploaded());
              next = found.segment().footer().indices().last() + 1;
            }
            case final Selection.Missing gap -> missing = gap;
          }
        }
        if (missing == null) {
          return run;
        }
        // no valid object holds the missed index, so the run through end starts at or after the
        // valid object starting at the lowest index of all those ending after it
        final var nextAvailable = missing.nextAvailable();
        if (nextAvailable == null || nextAvailable.firstIndex() > end) {
          return List.of();
        }
        from = nextAvailable.firstIndex();
      }
    }
  }

  private SegmentListing newListing(
      final LogId logId, final UUID historyId, final long fromIndex, final long probeAheadThrough) {
    return new SegmentListing(
        reader, prober, logId, historyId, fromIndex, probeAheadThrough, listPageSize);
  }

  /**
   * Lists the history once, probing each page from its end back to its newest valid segment holding
   * records, which supersedes every segment before it. Returns empty if no listed segment holds
   * records, or if only a segment ending before {@code startAfter} could supersede an invalid one.
   */
  private OptionalLong latestCoveredPosition(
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
            if (newest == null
                || invalid.listed().key().lastIndex() > newest.listed().key().lastIndex()) {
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
    return newest == null
        ? OptionalLong.empty()
        : OptionalLong.of(newest.footer().positions().orElseThrow().last());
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
      return new Probe.Invalid(pending.listed(), e);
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
      final String key = object.listed().object().key();
      final var backoff = RetryingObjectReader.newBackoff();
      for (int attempt = 1; ; attempt++) {
        final @Nullable Exception failure = readObject(object, lastIndex);
        if (failure == null) {
          return;
        }
        if (attempt >= RetryingObjectReader.MAX_ATTEMPTS) {
          throw new BackupLogException(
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
      final String key = object.listed().object().key();
      final BackupSegmentFooter footer = object.footer();
      final long passThrough = Math.min(footer.indices().last(), lastIndex);
      final var verifier = new BackupSegmentVerifier(footer);
      final var body =
          reader
              .openRange(key, 0, footer.bodyLength())
              .orElseThrow(
                  () -> new BackupLogException("Segment %s was deleted while read".formatted(key)));
      try (body;
          final var entries = object.segment().openEntries(body)) {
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
          throw new BackupLogException("Interrupted while reading segment " + key, e);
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
                            .formatted(
                                nextAvailable.listed().object().key(), nextAvailable.firstIndex()));
      }
      final var invalid = missing.firstInvalid();
      return invalid == null
          ? new BackupLogException(message)
          : new BackupLogException(
              message + "; ignored an invalid segment: " + invalid.getMessage(), invalid);
    }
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
