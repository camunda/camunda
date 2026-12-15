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
 * #MAX_PARALLEL_PROBES} probes, each at most one tail. Keys that are not canonical segment keys of
 * this log and history are ignored. {@link #close()} cancels the probes still running or queued.
 */
final class SegmentListing implements AutoCloseable {

  static final int MAX_PARALLEL_PROBES = 8;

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
   * index} may still end after them; the listing is exhausted then. A store that keeps failing
   * fails the selection.
   */
  Selection select(final long index) {
    Probe.@Nullable Valid nextAvailable = null;
    @Nullable BackupLogException firstInvalid = null;
    for (PendingProbe head; (head = nextProbe(index)) != null; ) {
      switch (head.await()) {
        case final Probe.Valid valid when valid.firstIndex() <= index -> {
          return new Selection.Found(valid);
        }
        case final Probe.Valid valid -> {
          if (nextAvailable == null || valid.firstIndex() < nextAvailable.firstIndex()) {
            nextAvailable = valid;
          }
        }
        case final Probe.Invalid invalid -> {
          LOG.warn("Ignoring invalid segment of history {}", historyId, invalid.error());
          if (firstInvalid == null) {
            firstInvalid = invalid.error();
          }
        }
      }
    }
    return new Selection.Missing(nextAvailable, firstInvalid);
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
