/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.raft.protocol.ReplicatableJournalRecord;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLog;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.journal.JournalMetaStore.InMemory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

final class RaftJournalReaderAdapterTest {

  @Test
  void shouldPreserveExactSerializedRecordAndBypassLimiterForHotTailReads() throws Exception {
    // given
    final var entry = BackupSegmentEntry.create(7L, 42L, new byte[] {1, 2, 3, 4});
    final byte[] serialized = new byte[entry.serializedRecord().capacity()];
    entry.serializedRecord().getBytes(0, serialized);
    final long checksum = crc32c(serialized);
    final var raftEntry = mock(IndexedRaftLogEntry.class);
    when(raftEntry.index()).thenReturn(7L);
    when(raftEntry.size()).thenReturn(serialized.length);
    when(raftEntry.getReplicatableJournalRecord())
        .thenReturn(new ReplicatableJournalRecord(2L, 7L, checksum, serialized));
    final var raftReader = mock(RaftLogReader.class);
    when(raftReader.reset()).thenReturn(7L);
    when(raftReader.hasNext()).thenReturn(true, false);
    when(raftReader.next()).thenReturn(raftEntry);
    when(raftReader.committedBytesUntilEnd()).thenReturn(1024L);
    final var limiter = mock(BackupReadRateLimiter.class);
    when(limiter.isUnlimited()).thenReturn(false);

    // when / then
    try (final var adapter = new RaftJournalReaderAdapter(raftReader, limiter, 4096L)) {
      assertThat(adapter.getNextIndex()).isEqualTo(7L);
      assertThat(adapter.hasNext()).isTrue();
      final var record = adapter.next();
      assertThat(record.index()).isEqualTo(7L);
      assertThat(record.asqn()).isEqualTo(42L);
      assertThat(record.checksum()).isEqualTo(checksum);
      final byte[] actualSerialized = new byte[record.serializedRecord().capacity()];
      record.serializedRecord().getBytes(0, actualSerialized);
      assertThat(actualSerialized).isEqualTo(serialized);
      assertThat(adapter.getNextIndex()).isEqualTo(8L);
    }
    verify(limiter, never()).acquire(anyLong());
  }

  @Test
  void shouldChargeRateLimiterForColdReadsAndCacheDistanceAcrossEntries() throws Exception {
    // given
    final var entry1 = BackupSegmentEntry.create(1L, 10L, new byte[] {1, 2, 3});
    final var entry2 = BackupSegmentEntry.create(2L, 20L, new byte[] {4, 5, 6});
    final var entry3 = BackupSegmentEntry.create(3L, 30L, new byte[] {7, 8, 9});
    final var raftEntries =
        List.of(mockEntry(entry1, 40_000), mockEntry(entry2, 40_000), mockEntry(entry3, 40_000));
    final var raftReader = mock(RaftLogReader.class);
    when(raftReader.reset()).thenReturn(1L);
    when(raftReader.hasNext()).thenReturn(true, true, true, false);
    when(raftReader.next()).thenReturn(raftEntries.get(0), raftEntries.get(1), raftEntries.get(2));
    when(raftReader.committedBytesUntilEnd()).thenReturn(1_000_000L);
    final var limiter = mock(BackupReadRateLimiter.class);
    when(limiter.isUnlimited()).thenReturn(false);

    // when / then
    try (final var adapter = new RaftJournalReaderAdapter(raftReader, limiter, 1024L)) {
      adapter.next();
      verify(limiter, never()).acquire(anyLong());

      adapter.next();
      verify(limiter).acquire(80_000L);

      adapter.next();
    }
    verify(limiter).acquire(40_000L);
    verify(raftReader, times(1)).committedBytesUntilEnd();
  }

  @Test
  void shouldReportZeroBytesUntilEndWhenNoCommittedEntriesRemain() {
    // given
    final var raftReader = mock(RaftLogReader.class);
    when(raftReader.reset()).thenReturn(5L);
    when(raftReader.hasNext()).thenReturn(false);
    when(raftReader.committedBytesUntilEnd()).thenReturn(999_999L);

    // when / then
    try (final var adapter =
        new RaftJournalReaderAdapter(raftReader, BackupReadRateLimiter.unlimited(), 1024L)) {
      assertThat(adapter.bytesUntilEnd()).isZero();
    }
  }

  @Test
  void shouldPaceLargeColdJournalReadInBoundedChunksBeforeReadCompletes(@TempDir final File dir)
      throws Exception {
    // given - one large 320 KiB cold application entry with hotTailBytes = 0
    final var registry = new SimpleMeterRegistry();
    try (final var raftLog =
        RaftLog.builder(registry)
            .withDirectory(dir)
            .withName("cold-pace-test")
            .withMetaStore(new InMemory())
            .build()) {
      final int payloadSize = 320 * 1024;
      final var payload = ByteBuffer.allocate(payloadSize).order(ByteOrder.LITTLE_ENDIAN);
      for (int i = 0; i < payloadSize; i += 4) {
        payload.putInt(i);
      }
      payload.flip();
      raftLog.append(new RaftLogEntry(1, new SerializedApplicationEntry(1L, 100L, payload)));
      raftLog.setCommitIndex(1L);
      final var acquiredChunks = new ArrayList<Long>();
      final var nextCompleted = new AtomicBoolean(false);
      final var acquiredBeforeNextCompleted = new AtomicBoolean(false);
      final var limiter = mock(BackupReadRateLimiter.class);
      when(limiter.isUnlimited()).thenReturn(false);
      Mockito.doAnswer(
              invocation -> {
                final long bytes = invocation.getArgument(0);
                acquiredChunks.add(bytes);
                if (!nextCompleted.get()) {
                  acquiredBeforeNextCompleted.set(true);
                }
                return null;
              })
          .when(limiter)
          .acquire(anyLong());

      // when
      try (final var adapter =
          new RaftJournalReaderAdapter(raftLog.openCommittedReader(), limiter, 0L)) {
        final var record = adapter.next();
        nextCompleted.set(true);
        assertThat(record.index()).isEqualTo(1L);
        assertThat(record.asqn()).isEqualTo(1L);
      }

      // then - paced in <= 64 KiB chunks before reader.next() returned
      assertThat(acquiredBeforeNextCompleted.get()).isTrue();
      assertThat(acquiredChunks).hasSizeGreaterThanOrEqualTo(5);
      assertThat(acquiredChunks)
          .allSatisfy(
              chunk ->
                  assertThat(chunk)
                      .isPositive()
                      .isLessThanOrEqualTo(RaftJournalReaderAdapter.COLD_CHARGE_CHUNK_BYTES));
    } finally {
      registry.close();
    }
  }

  @Test
  void shouldCountCommittedBytesUntilIndexWithoutReadingOrChargingEntries(@TempDir final File dir)
      throws Exception {
    // given - entries 1 and 2 are committed, entry 3 is not
    final var registry = new SimpleMeterRegistry();
    try (final var raftLog =
        RaftLog.builder(registry)
            .withDirectory(dir)
            .withName("bytes-until-index-test")
            .withMetaStore(new InMemory())
            .build()) {
      for (long index = 1; index <= 3; index++) {
        final var payload = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
        raftLog.append(new RaftLogEntry(1, new SerializedApplicationEntry(index, index, payload)));
      }
      raftLog.setCommitIndex(2L);
      final List<Long> entrySizes = new ArrayList<>();
      try (final var sizeReader = raftLog.openUncommittedReader()) {
        sizeReader.forEachRemaining(entry -> entrySizes.add((long) entry.size()));
      }
      final var limiter = mock(BackupReadRateLimiter.class);
      when(limiter.isUnlimited()).thenReturn(false);

      // when / then - every entry is cold, yet none is read or charged
      try (final var adapter =
          new RaftJournalReaderAdapter(raftLog.openCommittedReader(), limiter, 0L)) {
        assertThat(adapter.bytesUntilIndex(1L)).isEqualTo(entrySizes.get(0));
        assertThat(adapter.bytesUntilIndex(3L)).isEqualTo(entrySizes.get(0) + entrySizes.get(1));
        assertThat(adapter.getNextIndex()).isOne();
      }
      verify(limiter, never()).acquire(anyLong());
    } finally {
      registry.close();
    }
  }

  private static IndexedRaftLogEntry mockEntry(final BackupSegmentEntry entry, final int size) {
    final byte[] serialized = new byte[entry.serializedRecord().capacity()];
    entry.serializedRecord().getBytes(0, serialized);
    final var raftEntry = mock(IndexedRaftLogEntry.class);
    when(raftEntry.index()).thenReturn(entry.index());
    when(raftEntry.size()).thenReturn(size);
    when(raftEntry.getReplicatableJournalRecord())
        .thenReturn(
            new ReplicatableJournalRecord(1L, entry.index(), crc32c(serialized), serialized));
    return raftEntry;
  }

  private static long crc32c(final byte[] bytes) {
    final var crc = new CRC32C();
    crc.update(bytes);
    return crc.getValue();
  }
}
