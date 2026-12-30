/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.log.SegmentProber.Probe;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentLevel;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryLineage.Stretch;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.UploadGapMarker;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Merges the many small log segments uploaded by brokers (L0) into fewer, larger rollup segments
 * (L1), so that reading a backup needs fewer objects.
 *
 * <p>A rollup holds the same entries as the consecutive segments it was built from, each stored
 * once. All inputs are verified. Segments that are corrupt, disagree about an entry or are too
 * large to merge are logged and left as they are, without affecting other rollups.
 *
 * <p>The inputs are never deleted, so rolling up can simply be retried after a failure. At worst
 * this leaves a redundant rollup behind.
 *
 * <p>All methods block on I/O and must not run on actor threads.
 */
public final class BackupLogRollup {
  private static final Logger LOG = LoggerFactory.getLogger(BackupLogRollup.class);

  private final Limits limits;
  private final ObjectStore store;
  private final BackupCompressor compressor;
  private final Path scratchDirectory;
  private final RetryingObjectReader reader;
  private final SegmentProber prober;

  /**
   * @param compressor also limits how much is merged at once. If uploads share its budget, they may
   *     have to wait until a rollup is completely merged.
   * @param scratchDirectory holds temporary files while a rollup is built. They are deleted
   *     afterwards, but a crash can leave some behind.
   */
  public BackupLogRollup(
      final ObjectStore store, final BackupCompressor compressor, final Path scratchDirectory) {
    this(store, compressor, scratchDirectory, new Limits(65_536, 16L << 20, 256L << 20, 1L << 30));
  }

  BackupLogRollup(
      final ObjectStore store,
      final BackupCompressor compressor,
      final Path scratchDirectory,
      final Limits limits) {
    this.limits = limits;
    this.store = store;
    this.compressor = compressor;
    this.scratchDirectory = scratchDirectory;
    reader = new RetryingObjectReader(store, Thread::sleep);
    prober = new SegmentProber(reader, Runnable::run);
  }

  /**
   * Rolls up the broker segments of one part of the log.
   *
   * <p>Split a long log into fixed windows, for example one per day, and only pass windows that are
   * finished. Passing a window again after it has grown writes another rollup for the same entries.
   * A segment that starts before the window is not rolled up.
   *
   * @param stretch the window to roll up, with at most 65,536 segments. It belongs to a single
   *     history, so rollups never mix entries from before and after a fork.
   * @param cutoff only segments uploaded before this time are rolled up. Choose it so that brokers
   *     no longer upload to this window.
   * @return the number of rollups written, not counting skipped ones
   * @throws BackupLogException if the window has too many segments or the store fails
   * @throws IOException if reading, writing or merging fails for a reason other than the segments
   */
  public int rollUp(final LogId logId, final Stretch stretch, final Instant cutoff)
      throws IOException {
    if (stretch.afterIndex() == stretch.throughIndex()) {
      return 0;
    }
    final var inventory = inventory(logId, stretch, cutoff);
    final var inputs = inventory.inputs;
    // The store lists segments by their last index, but merging needs them by their first.
    inputs.sort(Comparator.comparingLong(Input::first));
    int published = 0;
    for (int start = 0; start < inputs.size(); ) {
      final int end = runEnd(inputs, start);
      final var run = inputs.subList(start, end);
      final long last = run.stream().mapToLong(Input::last).max().orElseThrow();
      if (run.size() > 1 && inventory.canPublish(run.getFirst().first(), last)) {
        try {
          publish(logId, run, inventory.gap(last));
          published++;
        } catch (final BackupSegmentException | RunTooLargeException e) {
          LOG.warn(
              "Skipping rollup of {} segments with entries {} to {} of {} in history {}",
              run.size(),
              run.getFirst().first(),
              last,
              logId,
              stretch.historyId(),
              e);
        }
      }
      start = end;
    }
    return published;
  }

  private Inventory inventory(final LogId logId, final Stretch stretch, final Instant cutoff) {
    final var history = stretch.historyId();
    final var prefix = logId.segmentsPrefix(history);
    final var inventory = new Inventory();
    String cursor = SegmentListing.startAfter(logId, history, stretch.afterIndex() + 1);
    int count = 0;
    while (true) {
      final var page = reader.list(prefix, cursor, BackupLogView.DEFAULT_LIST_PAGE_SIZE);
      if (page.isEmpty()) {
        return inventory;
      }
      for (final var listed : SegmentListing.matching(page, logId, history)) {
        final long last = listed.key().lastIndex();
        if (last > stretch.throughIndex()) {
          return inventory;
        }
        if (++count > limits.objects()) {
          throw new BackupLogException("Too many objects in " + stretch);
        }
        if (!listed.object().lastModified().isBefore(cutoff)) {
          inventory.defer(last);
          continue;
        }
        switch (prober.probe(listed, logId)) {
          case final Probe.Invalid invalid -> {
            LOG.warn("Ignoring invalid segment {}", listed.object().key(), invalid.error());
            inventory.defer(last);
          }
          case final Probe.Valid valid when valid.firstIndex() > stretch.afterIndex() ->
              inventory.add(valid);
          case Probe.Valid ignored -> inventory.defer(last);
        }
      }
      cursor = page.getLast().key();
    }
  }

  /**
   * Returns the end (exclusive) of the inputs to merge into one rollup. A rollup ends at a gap in
   * the log or once it is large enough, but never between overlapping segments.
   */
  private int runEnd(final List<Input> inputs, final int start) {
    long bytes = 0;
    long last = 0;
    int afterRecords = start;
    int end = start;
    while (end < inputs.size()) {
      final var next = inputs.get(end);
      if (end > start
          && next.first() > last
          && (next.first() - last > 1 || bytes >= limits.targetBytes())) {
        break;
      }
      bytes += next.footer().bodyLength();
      if (next.footer().positions().isPresent() || (afterRecords == end && next.first() <= last)) {
        afterRecords = end + 1;
      }
      last = Math.max(last, next.last());
      end++;
    }
    // Readers expect a segment with records to end with one, so leave trailing segments without
    // records to the next rollup.
    return afterRecords > start ? afterRecords : end;
  }

  /** Overlapping inputs are compared with each other, which takes a second decoder. */
  private static int decoderCount(final List<Input> run) {
    for (int i = 1; i < run.size(); i++) {
      if (run.get(i).first() <= run.get(i - 1).last()) {
        return 2;
      }
    }
    return 1;
  }

  private void publish(final LogId logId, final List<Input> run, final OptionalLong gap)
      throws IOException {
    final long bytes = run.stream().mapToLong(input -> input.footer().bodyLength()).sum();
    if (bytes > limits.stagedBytes()) {
      throw new RunTooLargeException(
          "Expected at most %d compressed bytes, but got %d"
              .formatted(limits.stagedBytes(), bytes));
    }
    Files.createDirectories(scratchDirectory);
    final var bodies = Files.createTempFile(scratchDirectory, "rollup-", ".bodies");
    try {
      download(run, bodies);
      final var output = Files.createTempFile(scratchDirectory, "rollup-", ".seg");
      try {
        final var footer =
            compressor.withRawFrameBuffers(
                decoderCount(run), () -> write(logId, run, bodies, output, gap));
        final var key = BackupSegmentKey.random(logId, footer.historyId(), footer.indices().last());
        store.putStagedFile(key.key(), output);
      } finally {
        Files.deleteIfExists(output);
      }
    } finally {
      Files.deleteIfExists(bodies);
    }
  }

  private void download(final List<Input> run, final Path bodies) throws IOException {
    try (final var out = new BufferedOutputStream(Files.newOutputStream(bodies))) {
      for (final var input : run) {
        final long length = input.footer().bodyLength();
        try (final var body =
            reader
                .openRange(input.key(), 0, length)
                .orElseThrow(() -> new IOException("Missing rollup input " + input.key()))) {
          if (body.transferTo(out) != length) {
            throw new IOException("Wrong body length for " + input.key());
          }
        }
      }
    }
  }

  private BackupSegmentFooter write(
      final LogId logId,
      final List<Input> run,
      final Path bodies,
      final Path output,
      final OptionalLong gap)
      throws IOException {
    final var options =
        BackupSegmentWriter.Options.DEFAULT
            .withLevel(BackupSegmentLevel.ROLLUP)
            .withExtraMetadata(UploadGapMarker.metadata(gap));
    try (final var stream = Files.newInputStream(bodies);
        final var entries = new RollupEntries(bodies, stream, run, limits.decodedBytes());
        final var out = new BufferedOutputStream(Files.newOutputStream(output));
        final var writer =
            BackupSegmentWriter.open(
                out, logId, run.getFirst().footer().historyId(), options, new MarkerIndex())) {
      while (true) {
        final var footer = compressor.compress(() -> entries.writeFrame(writer));
        if (footer != null) {
          return footer;
        }
      }
    }
  }

  /**
   * Bounds the resources used. Too many objects fail the whole pass, while a rollup exceeding
   * {@code stagedBytes} or {@code decodedBytes} is skipped.
   *
   * @param objects segments in the stretch
   * @param targetBytes compressed size after which a rollup is large enough
   * @param stagedBytes compressed input of one rollup, stored in the scratch directory
   * @param decodedBytes uncompressed data read to build one rollup
   */
  record Limits(int objects, long targetBytes, long stagedBytes, long decodedBytes) {}

  /** The segments of one rollup exceed a limit. */
  static final class RunTooLargeException extends IOException {
    RunTooLargeException(final String message) {
      super(message);
    }
  }

  /** The segments to roll up, and what is known about other segments ending at the same index. */
  private static final class Inventory {
    private final List<Input> inputs = new ArrayList<>();
    // By last index: a rollup starting at or after this first index is not needed or not allowed.
    private final Map<Long, Long> skipFrom = new HashMap<>();
    // By last index: the gap marker a rollup ending there must carry.
    private final Map<Long, Long> gaps = new HashMap<>();

    void add(final Probe.Valid valid) {
      final var footer = valid.footer();
      final long last = footer.indices().last();
      if (footer.level().equals(BackupSegmentLevel.BROKER)) {
        inputs.add(new Input(valid.listed().object().key(), footer));
      } else if (footer.level().equals(BackupSegmentLevel.ROLLUP)) {
        // Already rolled up from here, but a rollup starting earlier is still useful.
        skipFrom.merge(last, valid.firstIndex(), Math::min);
      } else {
        defer(last);
        return;
      }
      // A new leader reads the gap marker from the last segment, which may be our rollup.
      UploadGapMarker.read(valid.segment()).ifPresent(gap -> gaps.merge(last, gap, Math::max));
    }

    OptionalLong gap(final long last) {
      final var gap = gaps.get(last);
      return gap == null ? OptionalLong.empty() : OptionalLong.of(gap);
    }

    /** Skips rollups ending at {@code last} because a segment we can't use yet also ends there. */
    void defer(final long last) {
      skipFrom.put(last, 0L);
    }

    boolean canPublish(final long first, final long last) {
      final var skip = skipFrom.get(last);
      return skip == null || first < skip;
    }
  }

  /** A broker segment to roll up. */
  record Input(String key, BackupSegmentFooter footer) {
    long first() {
      return footer.indices().first();
    }

    long last() {
      return footer.indices().last();
    }
  }
}
