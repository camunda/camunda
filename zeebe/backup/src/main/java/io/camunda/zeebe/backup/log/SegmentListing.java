/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.log.SegmentProber.Listed;
import io.camunda.zeebe.backup.log.SegmentProber.PendingProbe;
import io.camunda.zeebe.backup.log.SegmentProber.Probe;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.LogId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Forward-only listing of one history's {@code .seg} objects of one log, starting at the first
 * object that can hold a given index, which selects the object to read for each next index.
 *
 * <p>Probes up to {@value #MAX_PARALLEL_PROBES} listed objects ahead in parallel, so a selection
 * walking many objects waits for about one tail fetch per {@value #MAX_PARALLEL_PROBES} objects.
 * Only objects ending by a given index are probed ahead, so a caller that knows where it stops
 * probes no objects it never examines. Holds at most one listed page and {@value
 * #MAX_PARALLEL_PROBES} probes, each at most one tail, plus up to {@value #MAX_CACHED_PROBES}
 * summaries past a possible gap. Keys not canonical for this log and history are ignored. {@link
 * #close()} cancels the probes still running or queued.
 */
final class SegmentListing implements AutoCloseable {

  static final int MAX_PARALLEL_PROBES = 8;
  static final int MAX_CACHED_PROBES = 16_384;

  private static final Logger LOG = LoggerFactory.getLogger(SegmentListing.class);

  /** The greatest random suffix, so a key built with it sorts after every key of its index. */
  private static final String MAX_RAND = "ffffffffffff";

  private final RetryingObjectReader reader;
  private final SegmentProber prober;
  private final LogId logId;
  private final UUID historyId;
  private final String prefix;
  private final long probeAheadThroughIndex;
  private final int pageSize;
  private final ArrayDeque<Listed> listed = new ArrayDeque<>();
  private final ArrayDeque<PendingProbe> probing = new ArrayDeque<>();
  private final Suffix suffix = new Suffix();
  private @Nullable String cursor;
  private boolean exhausted;

  SegmentListing(
      final RetryingObjectReader reader,
      final SegmentProber prober,
      final LogId logId,
      final UUID historyId,
      final long fromIndex,
      final long probeAheadThroughIndex,
      final int pageSize) {
    this.reader = reader;
    this.prober = prober;
    this.logId = logId;
    this.historyId = historyId;
    this.probeAheadThroughIndex = probeAheadThroughIndex;
    this.pageSize = pageSize;
    prefix = logId.segmentsPrefix(historyId);
    cursor = startAfter(logId, historyId, fromIndex);
  }

  /**
   * The exclusive listing cursor right before the first object that can hold {@code index}: the
   * greatest possible key of an object ending at {@code index - 1}, or {@code null} for index 1.
   */
  static @Nullable String startAfter(final LogId logId, final UUID historyId, final long index) {
    return index > 1 ? new BackupSegmentKey(logId, historyId, index - 1, MAX_RAND).key() : null;
  }

  /** Returns the canonical segment keys of this log and history on {@code page}, in order. */
  static List<Listed> matching(
      final List<StoredObject> page, final LogId logId, final UUID historyId) {
    final List<Listed> matching = new ArrayList<>(page.size());
    for (final StoredObject object : page) {
      BackupSegmentKey.tryParse(object.key())
          .filter(key -> key.logId().equals(logId) && key.historyId().equals(historyId))
          .ifPresent(key -> matching.add(new Listed(key, object)));
    }
    return matching;
  }

  /**
   * Selects the object to read for {@code index}, which must not be lower than in the previous
   * call: among valid objects holding {@code index}, the one with the lowest last index, and of
   * those the one with the smallest key. Objects ending before {@code index} are skipped.
   *
   * <p>An object that is corrupt, has a footer not matching its key, belongs to another log, or was
   * deleted is logged and ignored, so only a lack of valid objects fails the selection. If no
   * object holds {@code index}, every later object is examined, as one starting before {@code
   * index} may still end after them. The next call can resume at the lowest available index without
   * probing those objects again, except beyond the bounded cache. A store that keeps failing fails
   * the selection.
   */
  Selection select(final long index) {
    final var cached = suffix.takeCovering(index);
    if (cached != null) {
      return new Selection.Found(cached);
    }
    if (suffix.needsRelist(index)) {
      cursor = startAfter(logId, historyId, index);
      exhausted = false;
      suffix.clear();
    }
    for (PendingProbe head; (head = nextProbe(index)) != null; ) {
      switch (head.await()) {
        case final Probe.Valid valid when valid.firstIndex() <= index -> {
          // This object supersedes every earlier key examined for this index.
          suffix.clear();
          return new Selection.Found(valid);
        }
        case final Probe.Valid valid -> suffix.add(valid);
        case final Probe.Invalid invalid -> {
          LOG.warn("Ignoring invalid segment of history {}", historyId, invalid.error());
          suffix.add(invalid);
        }
      }
    }
    return suffix.missing();
  }

  /** Cancels the probes still running or queued. */
  @Override
  public void close() {
    probing.forEach(PendingProbe::cancel);
    probing.clear();
  }

  /**
   * Removes and returns the probe of the next object ending at or after {@code index}, after
   * starting probes for the objects following it that end by the index probed ahead through, up to
   * {@value #MAX_PARALLEL_PROBES} in total.
   */
  private @Nullable PendingProbe nextProbe(final long index) {
    for (PendingProbe first = probing.peekFirst();
        first != null && first.listed().key().lastIndex() < index;
        first = probing.peekFirst()) {
      probing.removeFirst();
      first.cancel();
    }
    for (Listed next = peekListed(index);
        next != null
            && probing.size() < MAX_PARALLEL_PROBES
            && (probing.isEmpty() || next.key().lastIndex() <= probeAheadThroughIndex);
        next = peekListed(index)) {
      listed.removeFirst();
      probing.addLast(prober.start(next, logId));
    }
    return probing.pollFirst();
  }

  /** Returns the next listed object ending at or after {@code index}, skipping earlier ones. */
  private @Nullable Listed peekListed(final long index) {
    while (true) {
      while (listed.isEmpty() && !exhausted) {
        loadPage();
      }
      final var next = listed.peekFirst();
      if (next == null || next.key().lastIndex() >= index) {
        return next;
      }
      listed.removeFirst();
    }
  }

  private void loadPage() {
    final var page = reader.list(prefix, cursor, pageSize);
    if (page.isEmpty()) {
      exhausted = true;
      return;
    }
    listed.addAll(matching(page, logId, historyId));
    cursor = page.getLast().key();
    exhausted = page.size() < pageSize;
  }

  /**
   * Objects examined past a possible gap, in key order. The first covering key wins, but to jump a
   * gap we need the smallest start among all remaining keys. Keep those minima in a second deque: a
   * later key starting earlier stays eligible longer, so the displaced start can never be the
   * minimum again. Each key enters and leaves each deque at most once.
   */
  private static final class Suffix {
    private final ArrayDeque<Probe.Valid> valid = new ArrayDeque<>();
    private final ArrayDeque<Probe.Valid> minima = new ArrayDeque<>();
    private final ArrayDeque<Probe.Invalid> invalid = new ArrayDeque<>();
    // Beyond the bound keep just enough to answer a miss, not to choose a covering key.
    private Probe.@Nullable Valid overflowStart;
    private Probe.@Nullable Invalid overflowError;

    void add(final Probe.Valid segment) {
      if (valid.size() + invalid.size() == MAX_CACHED_PROBES) {
        if (overflowStart == null || segment.firstIndex() < overflowStart.firstIndex()) {
          overflowStart = segment;
        }
        return;
      }
      valid.addLast(segment);
      while (!minima.isEmpty() && minima.getLast().firstIndex() > segment.firstIndex()) {
        minima.removeLast();
      }
      minima.addLast(segment);
    }

    void add(final Probe.Invalid error) {
      if (valid.size() + invalid.size() < MAX_CACHED_PROBES) {
        invalid.addLast(error);
      } else if (overflowError == null) {
        overflowError = error;
      }
    }

    Probe.@Nullable Valid takeCovering(final long index) {
      while (!invalid.isEmpty() && invalid.getFirst().lastIndex() < index) {
        invalid.removeFirst();
      }
      while (!valid.isEmpty() && valid.getFirst().footer().indices().last() < index) {
        removeFirst();
      }
      if (minima.isEmpty() || minima.getFirst().firstIndex() > index) {
        return null;
      }
      while (valid.getFirst().firstIndex() > index) {
        removeFirst();
      }
      return removeFirst();
    }

    boolean needsRelist(final long index) {
      // A gap is known until an uncached key can cover it or the first uncached error expires.
      return (overflowStart != null && overflowStart.firstIndex() <= index)
          || (overflowError != null && overflowError.lastIndex() < index);
    }

    Selection.Missing missing() {
      var next = minima.peekFirst();
      if (overflowStart != null
          && (next == null || overflowStart.firstIndex() < next.firstIndex())) {
        next = overflowStart;
      }
      final var firstInvalid = invalid.isEmpty() ? overflowError : invalid.getFirst();
      return new Selection.Missing(next, firstInvalid == null ? null : firstInvalid.error());
    }

    private Probe.Valid removeFirst() {
      final var first = valid.removeFirst();
      if (first == minima.peekFirst()) {
        minima.removeFirst();
      }
      return first;
    }

    void clear() {
      valid.clear();
      minima.clear();
      invalid.clear();
      overflowStart = null;
      overflowError = null;
    }
  }

  /** The outcome of {@link #select(long)}. */
  sealed interface Selection {

    /** The object to read for the requested index. */
    record Found(Probe.Valid segment) implements Selection {}

    /**
     * No valid object holds the requested index; {@code nextAvailable} is the valid later object
     * starting at the lowest index, if any, and {@code firstInvalid} tells why the first invalid
     * object examined was ignored, if any.
     */
    record Missing(Probe.@Nullable Valid nextAvailable, @Nullable BackupLogException firstInvalid)
        implements Selection {}
  }
}
