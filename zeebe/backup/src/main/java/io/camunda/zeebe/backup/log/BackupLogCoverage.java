/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.log.SegmentListing.Selection;
import io.camunda.zeebe.backup.segment.HistoryLineage;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.PositionRange;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Tail-only counterpart of BackupLogView.streamUntilPosition for retention planning. */
public final class BackupLogCoverage {
  private final RetryingObjectReader reader;
  private final SegmentProber prober;

  public BackupLogCoverage(final ObjectStore store) {
    reader = new RetryingObjectReader(store, Thread::sleep);
    prober = new SegmentProber(reader, Runnable::run);
  }

  /**
   * A child tail can advertise a record from before the fork. Even a later object can overlap
   * farther back, so consider every object that could serve a selectable snapshot's tail.
   */
  public long earliestTailPosition(final LogId logId, final UUID history, final long fromIndex) {
    final var prefix = logId.segmentsPrefix(history);
    String cursor = SegmentListing.startAfter(logId, history, fromIndex);
    long earliest = Long.MAX_VALUE;
    while (true) {
      final var page = reader.list(prefix, cursor, BackupLogView.DEFAULT_LIST_PAGE_SIZE);
      for (final var listed : SegmentListing.matching(page, logId, history)) {
        if (!(prober.probe(listed, logId) instanceof final SegmentProber.Probe.Valid valid)) {
          continue;
        }
        final var positions = valid.footer().positions();
        if (positions.isPresent()) {
          earliest = Math.min(earliest, positions.get().first());
          if (earliest <= 1) {
            return earliest;
          }
        }
      }
      if (page.size() < BackupLogView.DEFAULT_LIST_PAGE_SIZE) {
        return earliest;
      }
      cursor = page.getLast().key();
    }
  }

  /**
   * Descriptors give a checkpoint position, not an index. Walk the same objects as restore until
   * one reaches that position. Return the contiguous range advertised by the selected footers, or
   * empty on a gap. Footers cannot prove record contents or entry boundaries.
   */
  public Optional<PositionRange> coverageThrough(
      final LogId logId,
      final HistoryLineage lineage,
      final Map<UUID, HistoryManifest> histories,
      final long fromIndex,
      final long checkpoint) {
    final var stretches = lineage.stretches();
    long first = -1;
    long last = -1;
    for (int i = 0; i < stretches.size(); i++) {
      final var stretch = stretches.get(i);
      long next = Math.max(fromIndex, stretch.afterIndex() + 1);
      if (next == stretch.afterIndex() + 1) {
        final long boundary =
            histories.get(stretch.historyId()) instanceof final HistoryManifest.Fork fork
                ? fork.forkPosition()
                : 0;
        if (last >= 0 && last != boundary) {
          return Optional.empty();
        }
        last = boundary;
      }
      if (next > stretch.throughIndex()) {
        continue;
      }
      // A parent object may also hold records abandoned by the fork.
      final long throughPosition =
          i + 1 == stretches.size()
              ? Long.MAX_VALUE
              : ((HistoryManifest.Fork)
                      Objects.requireNonNull(histories.get(stretches.get(i + 1).historyId())))
                  .forkPosition();
      try (final var listing =
          new SegmentListing(
              reader,
              prober,
              logId,
              stretch.historyId(),
              next,
              0,
              BackupLogView.DEFAULT_LIST_PAGE_SIZE)) {
        while (next <= stretch.throughIndex()) {
          if (!(listing.select(next) instanceof final Selection.Found found)) {
            return Optional.empty();
          }
          final var footer = found.segment().footer();
          final boolean overlap = footer.indices().first() < next;
          next = footer.indices().last() + 1;
          if (footer.positions().isEmpty()) {
            continue;
          }
          // Restore skips the prefix of an overlapping object, including pre-fork records.
          final var positions = footer.positions().get();
          final long start = overlap ? Math.max(positions.first(), last + 1) : positions.first();
          if (last >= 0 && start != last + 1) {
            return Optional.empty();
          }
          if (footer.indices().last() <= stretch.throughIndex()
              && positions.last() > throughPosition) {
            return Optional.empty();
          }
          final long end = Math.min(positions.last(), throughPosition);
          if (start > end) {
            continue;
          }
          if (first < 0) {
            first = start;
          }
          last = end;
          if (last >= checkpoint) {
            return first <= checkpoint
                ? Optional.of(new PositionRange(first, last))
                : Optional.empty();
          }
        }
      }
    }
    return Optional.empty();
  }
}
