/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.LogId;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Finds the latest valid segment {@link LogUploader} uploaded for a history, and the latest record
 * position uploaded up to it. Segments that are truncated, unreadable, or whose footer or metadata
 * do not match their key are skipped, so they never supply the recovered position.
 */
final class StoreTailLookup {

  /** The highest random suffix of a segment key, so its key sorts last among those of its index. */
  private static final String LAST_SEGMENT_KEY_RAND = "ffffffffffff";

  private static final Logger LOG = LoggerFactory.getLogger(StoreTailLookup.class);

  private final ObjectStore objectStore;
  private final int listPageSize;

  StoreTailLookup(final ObjectStore objectStore, final int listPageSize) {
    if (listPageSize <= 0) {
      throw new IllegalArgumentException("Expected positive listPageSize, got " + listPageSize);
    }
    this.objectStore = objectStore;
    this.listPageSize = listPageSize;
  }

  /**
   * Lists only segments that end at or after {@code minLastIndex} first, so a failover on a
   * long-lived history does not list its whole past. Falls back to listing the whole history if
   * that finds no segment (to report a gap against the true store tail) or only recordless ones (to
   * look further back for the uploaded position).
   */
  Optional<StoreTail> find(final LogId logId, final UUID historyId, final long minLastIndex) {
    if (minLastIndex >= 1L) {
      // Sorts after every key of a segment ending at minLastIndex - 1, and before every key
      // of a segment ending at minLastIndex.
      final String startAfter =
          new BackupSegmentKey(logId, historyId, minLastIndex - 1L, LAST_SEGMENT_KEY_RAND).key();
      final var bounded = find(logId, historyId, startAfter);
      if (bounded.isPresent() && bounded.get().position().isPresent()) {
        return bounded;
      }
    }
    return find(logId, historyId, null);
  }

  private Optional<StoreTail> find(
      final LogId logId, final UUID historyId, final @Nullable String firstStartAfter) {
    final String prefix = logId.segmentsPrefix(historyId);
    // Keep one cursor per page holding segments and only the last such page, so heap stays
    // O(listPageSize) even for long-lived histories.
    final List<@Nullable String> pageStartAfters = new ArrayList<>();
    List<ListedSegment> lastPage = List.of();
    String startAfter = firstStartAfter;
    while (true) {
      final List<StoredObject> page = objectStore.list(prefix, startAfter, listPageSize);
      final List<ListedSegment> matched = segmentsOf(page, logId, historyId);
      if (!matched.isEmpty()) {
        pageStartAfters.add(startAfter);
        lastPage = matched;
      }
      if (page.size() < listPageSize) {
        break;
      }
      startAfter = page.getLast().key();
    }

    // Walk backward from the last page to the highest valid segment and, if it is recordless,
    // further back until a segment with a record position is found.
    BackupSegment tailSegment = null;
    String tailSegmentKey = null;
    OptionalLong latestPosition = OptionalLong.empty();
    for (int pageIdx = pageStartAfters.size() - 1;
        pageIdx >= 0 && latestPosition.isEmpty();
        pageIdx--) {
      final List<ListedSegment> pageSegments =
          pageIdx == pageStartAfters.size() - 1
              ? lastPage
              : segmentsOf(
                  objectStore.list(prefix, pageStartAfters.get(pageIdx), listPageSize),
                  logId,
                  historyId);
      for (int i = pageSegments.size() - 1; i >= 0 && latestPosition.isEmpty(); i--) {
        final var opened = openValidated(pageSegments.get(i), logId, historyId);
        if (opened.isPresent()) {
          if (tailSegment == null) {
            tailSegment = opened.get();
            tailSegmentKey = pageSegments.get(i).object().key();
          }
          final var positions = opened.get().footer().positions();
          if (positions.isPresent()) {
            latestPosition = OptionalLong.of(positions.get().last());
          }
        }
      }
    }
    if (tailSegment == null || tailSegmentKey == null) {
      return Optional.empty();
    }

    final long latestIndex = tailSegment.footer().indices().last();
    final byte[] marker =
        tailSegment.metadata().unknown().get(LogUploader.METADATA_KEY_NON_CONTIGUOUS);
    return Optional.of(
        new StoreTail(
            tailSegmentKey,
            tailSegment.footer().indices().first(),
            latestIndex,
            latestPosition,
            nonContiguousSince(marker, latestIndex)));
  }

  /** A marker without a valid index still bounds the gap by the segment it marks. */
  private static OptionalLong nonContiguousSince(
      final byte @Nullable [] marker, final long segmentLastIndex) {
    if (marker == null) {
      return OptionalLong.empty();
    }
    final long since = marker.length == Long.BYTES ? ByteBuffer.wrap(marker).getLong() : 0L;
    return OptionalLong.of(since > 0L ? since : segmentLastIndex);
  }

  private static List<ListedSegment> segmentsOf(
      final List<StoredObject> page, final LogId logId, final UUID historyId) {
    final List<ListedSegment> matched = new ArrayList<>();
    for (final StoredObject obj : page) {
      BackupSegmentKey.tryParse(obj.key())
          .filter(key -> key.logId().equals(logId) && key.historyId().equals(historyId))
          .ifPresent(key -> matched.add(new ListedSegment(key, obj)));
    }
    return matched;
  }

  private Optional<BackupSegment> openValidated(
      final ListedSegment segment, final LogId expectedLogId, final UUID expectedHistoryId) {
    final StoredObject obj = segment.object();
    if (obj.size() < BackupSegmentFooter.LENGTH) {
      LOG.warn("Ignoring truncated segment '{}' ({} bytes)", obj.key(), obj.size());
      return Optional.empty();
    }
    try {
      final var opened =
          BackupSegment.open(
              obj.size(),
              (offset, length) ->
                  objectStore
                      .getRange(obj.key(), offset, Math.toIntExact(length))
                      .orElseThrow(
                          () ->
                              new BackupSegmentException.Corrupt(
                                  "Object disappeared while reading " + obj.key())));
      final var footer = opened.footer();
      if (!footer.historyId().equals(expectedHistoryId)
          || footer.indices().last() != segment.key().lastIndex()
          || !opened.metadata().logId().equals(expectedLogId)) {
        LOG.warn(
            "Ignoring segment '{}' whose metadata/footer does not match key (footer history={}, lastIndex={}, logId={})",
            obj.key(),
            footer.historyId(),
            footer.indices().last(),
            opened.metadata().logId());
        return Optional.empty();
      }
      return Optional.of(opened);
    } catch (final IOException e) {
      LOG.warn("Ignoring unreadable segment '{}'", obj.key(), e);
      return Optional.empty();
    }
  }

  /**
   * The latest valid uploaded segment of a history.
   *
   * @param segmentKey the segment's object key
   * @param firstIndex the first index the segment holds
   * @param index the last index the segment holds
   * @param position the latest record position uploaded up to it, if any segment holds records
   * @param nonContiguousSince the index its non-contiguous marker bounds the latest gap by, or
   *     empty if it has no marker
   */
  record StoreTail(
      String segmentKey,
      long firstIndex,
      long index,
      OptionalLong position,
      OptionalLong nonContiguousSince) {}

  private record ListedSegment(BackupSegmentKey key, StoredObject object) {}
}
