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
import io.camunda.zeebe.backup.common.BackupSegmentMetadataKeys;
import io.camunda.zeebe.backup.segment.BackupSegment;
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

/** Finds the last valid segment of a history, without looking back for earlier records. */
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
   * that finds no segment, to report a gap against the true store tail.
   */
  Optional<StoreTail> find(final LogId logId, final UUID historyId, final long minLastIndex) {
    if (minLastIndex >= 1L) {
      // Sorts after every key of a segment ending at minLastIndex - 1, and before every key
      // of a segment ending at minLastIndex.
      final String startAfter =
          new BackupSegmentKey(logId, historyId, minLastIndex - 1L, LAST_SEGMENT_KEY_RAND).key();
      final var bounded = find(logId, historyId, startAfter);
      if (bounded.isPresent()) {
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

    for (int pageIdx = pageStartAfters.size() - 1; pageIdx >= 0; pageIdx--) {
      final List<ListedSegment> pageSegments =
          pageIdx == pageStartAfters.size() - 1
              ? lastPage
              : segmentsOf(
                  objectStore.list(prefix, pageStartAfters.get(pageIdx), listPageSize),
                  logId,
                  historyId);
      for (final var segment : pageSegments.reversed()) {
        final var tail = openValidated(segment, logId, historyId);
        if (tail.isPresent()) {
          return tail;
        }
      }
    }
    return Optional.empty();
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

  private Optional<StoreTail> openValidated(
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
                      .filter(bytes -> bytes.length == length)
                      .orElseThrow(
                          () ->
                              new IllegalStateException("Incomplete range read for " + obj.key())));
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
      final byte[] marker =
          opened.metadata().unknown().get(BackupSegmentMetadataKeys.NON_CONTIGUOUS);
      return Optional.of(
          new StoreTail(obj.key(), footer, nonContiguousSince(marker, footer.indices().last())));
    } catch (final IOException e) {
      LOG.warn("Ignoring unreadable segment '{}'", obj.key(), e);
      return Optional.empty();
    }
  }

  /**
   * Only the discovered segment. Earlier record positions require separate replication evidence.
   */
  record StoreTail(String segmentKey, BackupSegmentFooter footer, OptionalLong nonContiguousSince) {
    long index() {
      return footer.indices().last();
    }
  }

  private record ListedSegment(BackupSegmentKey key, StoredObject object) {}
}
