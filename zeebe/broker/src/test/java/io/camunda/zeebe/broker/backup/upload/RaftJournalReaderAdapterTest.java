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

import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLog;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.log.entry.InitialEntry;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.journal.JournalMetaStore.InMemory;
import io.camunda.zeebe.journal.JournalRecord;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.zip.CRC32C;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RaftJournalReaderAdapterTest {

  @Test
  void shouldPreserveExactSerializedRecordAndBypassLimiterForHotTailReads() throws Exception {
    // given
    final var entry = BackupSegmentEntry.create(7L, 42L, new byte[] {1, 2, 3, 4});
    final byte[] serialized = new byte[entry.serializedRecord().capacity()];
    entry.serializedRecord().getBytes(0, serialized);
    final long checksum = crc32c(serialized);
    final var raftEntry = mockEntry(entry, serialized.length);
    final var raftReader = mock(RaftLogReader.class);
    when(raftReader.reset()).thenReturn(7L);
    when(raftReader.hasNext()).thenReturn(true, false);
    when(raftReader.next()).thenReturn(raftEntry);
    when(raftReader.bytesUntilEnd()).thenReturn(1024L);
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
  void shouldChargeColdReadsOnlyAtPacingBoundariesAndCacheDistanceAcrossEntries() throws Exception {
    // given - three cold 40 KB entries; two of them exceed one 64 KiB chunk
    final var raftReader = coldReader(1_000_000L, 40_000, 40_000, 40_000);
    final var limiter = mock(BackupReadRateLimiter.class);
    when(limiter.isUnlimited()).thenReturn(false);

    // when / then
    try (final var adapter = new RaftJournalReaderAdapter(raftReader, limiter, 1024L)) {
      adapter.next();
      verify(limiter, never()).acquire(anyLong());

      adapter.next();
      verify(limiter, never()).acquire(anyLong());
      adapter.settlePacing();
      verify(limiter).acquire(80_000L);

      adapter.next();
      adapter.settlePacing();
      verify(limiter).acquire(40_000L);
    }
    verify(limiter, times(2)).acquire(anyLong());
    verify(raftReader, times(1)).bytesUntilEnd();
  }

  @Test
  void shouldChargeOnlyColdReadsEvenAfterEnteringHotTail() throws Exception {
    // given - 200 KB to the tail with a 100 KB hot tail: three cold reads, then hot reads
    final var raftReader = coldReader(200_000L, 40_000, 40_000, 40_000, 40_000, 40_000);
    final var limiter = mock(BackupReadRateLimiter.class);
    when(limiter.isUnlimited()).thenReturn(false);

    try (final var adapter = new RaftJournalReaderAdapter(raftReader, limiter, 100_000L)) {
      // when - three cold reads followed by two hot reads
      adapter.next();
      adapter.next();
      adapter.next();
      adapter.next();
      adapter.next();

      adapter.settlePacing();

      // then
      verify(limiter).acquire(120_000L);
      verify(limiter, times(1)).acquire(anyLong());
    }
  }

  @Test
  void shouldDropUnchargedColdBytesOnCloseWithoutThrowingOnInterruptedThread() {
    // given - a real limiter whose acquire throws on an interrupted thread
    final var raftReader = coldReader(1_000_000L, 40_000);
    final var limiter = BackupReadRateLimiter.of(BackupReadRateLimiter.MIN_BYTES_PER_SECOND);
    final var adapter = new RaftJournalReaderAdapter(raftReader, limiter, 0L);
    adapter.next();

    try {
      // when
      Thread.currentThread().interrupt();
      adapter.close();

      // then
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      verify(raftReader).close();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void shouldChargeAlternatingColdEntriesAcrossLookaheadRewinds(@TempDir final File dir)
      throws Exception {
    // given - alternating application and initial entries
    final var registry = new SimpleMeterRegistry();
    try (final var log =
        RaftLog.builder(registry)
            .withDirectory(dir)
            .withName("rewinds")
            .withMetaStore(new InMemory())
            .build()) {
      for (long index = 1; index <= 7; index++) {
        log.append(
            new RaftLogEntry(
                1,
                index % 2 == 0
                    ? new InitialEntry()
                    : new SerializedApplicationEntry(
                        index, index, ByteBuffer.allocate(12 * 1024))));
      }
      log.setCommitIndex(7);
      final var limiter = mock(BackupReadRateLimiter.class);
      try (final var adapter =
          new RaftJournalReaderAdapter(
              log.openCommittedReaderFailingOnMissingEntries(), limiter, 0)) {
        // when - scan and replay each initial entry through the next application entry
        long bytes = 0;
        for (final long index : new long[] {1, 2, 3, 2, 3, 4, 5, 4, 5, 6, 7}) {
          if (index < adapter.getNextIndex()) {
            adapter.seek(index);
          }
          bytes += adapter.next().size();
        }

        verify(limiter, never()).acquire(anyLong());
        adapter.settlePacing();

        // then
        verify(limiter).acquire(bytes);
      }
    } finally {
      registry.close();
    }
  }

  @Test
  void shouldSeekWithoutChargingOnInterruptedThread() {
    // given - a real limiter whose acquire throws on an interrupted thread
    final var raftReader = coldReader(1_000_000L, 40_000);
    when(raftReader.seek(1L)).thenReturn(1L);
    final var limiter = BackupReadRateLimiter.of(BackupReadRateLimiter.MIN_BYTES_PER_SECOND);
    try (final var adapter = new RaftJournalReaderAdapter(raftReader, limiter, 0L)) {
      adapter.next();

      try {
        // when
        Thread.currentThread().interrupt();
        final long nextIndex = adapter.seek(1L);

        // then
        assertThat(nextIndex).isOne();
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
      } finally {
        Thread.interrupted();
      }
    }
  }

  @Test
  void shouldReportZeroBytesUntilEndWhenNoCommittedEntriesRemain() {
    // given
    final var raftReader = mock(RaftLogReader.class);
    when(raftReader.reset()).thenReturn(5L);
    when(raftReader.hasNext()).thenReturn(false);
    when(raftReader.bytesUntilEnd()).thenReturn(999_999L);

    // when / then
    try (final var adapter =
        new RaftJournalReaderAdapter(raftReader, BackupReadRateLimiter.unlimited(), 1024L)) {
      assertThat(adapter.bytesUntilEnd()).isZero();
    }
  }

  @Test
  void shouldChargeLargeColdJournalEntryOnceAfterReadingIt(@TempDir final File dir)
      throws Exception {
    // given - one large 320 KiB cold application entry with hotTailBytes = 0
    final var registry = new SimpleMeterRegistry();
    try (final var raftLog =
        RaftLog.builder(registry)
            .withDirectory(dir)
            .withName("cold-charge-test")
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
      final var limiter = mock(BackupReadRateLimiter.class);
      when(limiter.isUnlimited()).thenReturn(false);

      // when
      try (final var adapter =
          new RaftJournalReaderAdapter(
              raftLog.openCommittedReaderFailingOnMissingEntries(), limiter, 0L)) {
        final var record = adapter.next();
        assertThat(record.index()).isEqualTo(1L);
        assertThat(record.asqn()).isEqualTo(1L);
        // The uploader owns the only heap copy; the adapter borrows the mapped journal bytes.
        assertThat(record.serializedRecord().byteArray()).isNull();
        assertThat(record.data().byteArray()).isNull();

        verify(limiter, never()).acquire(anyLong());
        adapter.settlePacing();

        // then - the whole entry is charged in one call
        verify(limiter).acquire(record.size());
        assertThat(record.size()).isGreaterThan(payloadSize);
      }
      verify(limiter, times(1)).acquire(anyLong());
    } finally {
      registry.close();
    }
  }

  @Test
  void shouldMeasureBytesUntilEndWithoutReadingOrChargingEntries(@TempDir final File dir)
      throws Exception {
    // given - three committed entries
    final var registry = new SimpleMeterRegistry();
    try (final var raftLog =
        RaftLog.builder(registry)
            .withDirectory(dir)
            .withName("bytes-until-end-test")
            .withMetaStore(new InMemory())
            .build()) {
      for (long index = 1; index <= 3; index++) {
        final var payload = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN);
        raftLog.append(new RaftLogEntry(1, new SerializedApplicationEntry(index, index, payload)));
      }
      raftLog.setCommitIndex(3L);
      final var limiter = mock(BackupReadRateLimiter.class);
      when(limiter.isUnlimited()).thenReturn(false);

      // when / then - every entry is cold, yet none is read or charged
      try (final var adapter =
          new RaftJournalReaderAdapter(raftLog.openCommittedReader(), limiter, 0L)) {
        assertThat(adapter.bytesUntilEnd()).isGreaterThanOrEqualTo(3 * 1024L);
        assertThat(adapter.getNextIndex()).isOne();
      }
      verify(limiter, never()).acquire(anyLong());
    } finally {
      registry.close();
    }
  }

  private static RaftLogReader coldReader(final long bytesUntilEnd, final int... entrySizes) {
    final var raftReader = mock(RaftLogReader.class);
    when(raftReader.reset()).thenReturn(1L);
    when(raftReader.hasNext()).thenReturn(true);
    when(raftReader.bytesUntilEnd()).thenReturn(bytesUntilEnd);
    final var entries = new ArrayList<IndexedRaftLogEntry>();
    for (int i = 0; i < entrySizes.length; i++) {
      final long index = i + 1L;
      entries.add(
          mockEntry(BackupSegmentEntry.create(index, index * 10, new byte[] {1}), entrySizes[i]));
    }
    final var answers = new ArrayDeque<>(entries);
    when(raftReader.next()).thenAnswer(invocation -> answers.removeFirst());
    return raftReader;
  }

  private static IndexedRaftLogEntry mockEntry(final BackupSegmentEntry entry, final int size) {
    final byte[] serialized = new byte[entry.serializedRecord().capacity()];
    entry.serializedRecord().getBytes(0, serialized);
    final var raftEntry = mock(IndexedRaftLogEntry.class);
    when(raftEntry.index()).thenReturn(entry.index());
    when(raftEntry.size()).thenReturn(size);
    final var record = mock(JournalRecord.class);
    when(record.index()).thenReturn(entry.index());
    when(record.serializedRecord()).thenReturn(entry.serializedRecord());
    when(record.checksum()).thenReturn(crc32c(serialized));
    when(raftEntry.record()).thenReturn(record);
    return raftEntry;
  }

  private static long crc32c(final byte[] bytes) {
    final var crc = new CRC32C();
    crc.update(bytes);
    return crc.getValue();
  }
}
