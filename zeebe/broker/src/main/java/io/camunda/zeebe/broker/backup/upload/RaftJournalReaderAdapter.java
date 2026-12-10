/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLogReader;
import io.camunda.zeebe.backup.common.BackupReadRateLimiter;
import io.camunda.zeebe.backup.common.RateLimitedInputStream;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * Adapts a committed {@link RaftLogReader} to the {@link JournalReader} contract used by {@link
 * io.camunda.zeebe.backup.upload.LogUploader}, preserving exact on-disk {@code RecordData} bytes
 * and CRC32C checksums via {@link IndexedRaftLogEntry#getReplicatableJournalRecord()} while
 * throttling only cold catch-up reads via {@link BackupReadRateLimiter}.
 *
 * <p>Reads whose remaining distance to the committed tail ({@link #bytesUntilEnd()}) is at or below
 * {@code hotTailBytes} (default 32 MiB, resident in OS page cache during steady state) bypass the
 * rate limiter completely so low-lag uploads incur zero added latency. Distance to the committed
 * tail is cached and decremented as entries are read, refreshing on seeks and every {@value
 * #DISTANCE_REFRESH_BYTES} bytes read rather than scanning journal segments on every entry.
 *
 * <p>Only {@link #next()} is charged. Seeks read and verify the records they pass from the nearest
 * journal index entry without charging them, so every ASQN they index or position on is
 * checksummed; the distance probe skips journal records by their metadata without reading their
 * payloads.
 */
public final class RaftJournalReaderAdapter implements JournalReader {

  static final long DEFAULT_HOT_TAIL_BYTES = 32L * 1024 * 1024;
  static final int COLD_CHARGE_CHUNK_BYTES = RateLimitedInputStream.MAX_BYTES_PER_READ;
  static final long DISTANCE_REFRESH_BYTES = 4L * 1024 * 1024;

  private final RaftLogReader reader;
  private final BackupReadRateLimiter readRateLimiter;
  private final long hotTailBytes;

  private long nextIndex;
  private long pendingColdBytes;
  private long cachedBytesUntilEnd = -1L;
  private long bytesReadSinceRefresh;
  private boolean pacerInstalled;
  private int pacedBytesInCurrentEntry;

  public RaftJournalReaderAdapter(
      final RaftLogReader reader, final BackupReadRateLimiter readRateLimiter) {
    this(reader, readRateLimiter, DEFAULT_HOT_TAIL_BYTES);
  }

  RaftJournalReaderAdapter(
      final RaftLogReader reader,
      final BackupReadRateLimiter readRateLimiter,
      final long hotTailBytes) {
    if (hotTailBytes < 0L) {
      throw new IllegalArgumentException("Expected non-negative hotTailBytes, got " + hotTailBytes);
    }
    this.reader = Objects.requireNonNull(reader, "reader");
    this.readRateLimiter = Objects.requireNonNull(readRateLimiter, "readRateLimiter");
    this.hotTailBytes = hotTailBytes;
    nextIndex = reader.reset();
  }

  @Override
  public long seek(final long index) {
    clearPacer();
    flushColdCharge();
    invalidateDistanceCache();
    nextIndex = reader.seek(index);
    return nextIndex;
  }

  @Override
  public long seekToFirst() {
    clearPacer();
    flushColdCharge();
    invalidateDistanceCache();
    nextIndex = reader.reset();
    return nextIndex;
  }

  @Override
  public long seekToLast() {
    clearPacer();
    flushColdCharge();
    invalidateDistanceCache();
    nextIndex = reader.seekToLast();
    return nextIndex;
  }

  @Override
  public long seekToAsqn(final long asqn) {
    clearPacer();
    flushColdCharge();
    invalidateDistanceCache();
    nextIndex = reader.seekToAsqn(asqn);
    return nextIndex;
  }

  @Override
  public long seekToAsqn(final long asqn, final long indexUpperBound) {
    throw new UnsupportedOperationException(
        "Committed RaftLogReader does not support an explicit index upper bound");
  }

  @Override
  public long getNextIndex() {
    return nextIndex;
  }

  @Override
  public long bytesUntilEnd() {
    final long remaining = reader.hasNext() ? Math.max(0L, reader.committedBytesUntilEnd()) : 0L;
    cachedBytesUntilEnd = remaining;
    bytesReadSinceRefresh = 0L;
    return remaining;
  }

  /**
   * Measures committed entries through {@code inclusiveEndIndex} from their metadata, rather than
   * through the inherited default that reads them and so would charge the rate limiter.
   */
  @Override
  public long bytesUntilIndex(final long inclusiveEndIndex) {
    return reader.hasNext() ? Math.max(0L, reader.committedBytesUntilIndex(inclusiveEndIndex)) : 0L;
  }

  @Override
  public boolean hasNext() {
    return reader.hasNext();
  }

  @Override
  public JournalRecord next() {
    final boolean cold = preparePacingForNextRead();
    pacedBytesInCurrentEntry = 0;
    final IndexedRaftLogEntry entry = reader.next();
    nextIndex = entry.index() + 1L;
    final var replicatable = entry.getReplicatableJournalRecord();
    final var serialized = new UnsafeBuffer(replicatable.serializedJournalRecord());
    final var decoded = io.camunda.zeebe.log.format.JournalRecord.readFrom(serialized);

    accountEntryRead(entry.size(), cold);

    return new AdaptedRecord(
        replicatable.index(),
        decoded.asqn(),
        replicatable.checksum(),
        decoded.data(),
        serialized,
        entry.size());
  }

  @Override
  public void close() {
    try {
      clearPacer();
      flushColdCharge();
    } finally {
      reader.close();
    }
  }

  private boolean preparePacingForNextRead() {
    if (readRateLimiter.isUnlimited()) {
      return false;
    }
    if (cachedBytesUntilEnd < 0L || bytesReadSinceRefresh >= DISTANCE_REFRESH_BYTES) {
      cachedBytesUntilEnd = reader.hasNext() ? Math.max(0L, reader.committedBytesUntilEnd()) : 0L;
      bytesReadSinceRefresh = 0L;
    }
    final boolean cold = cachedBytesUntilEnd > hotTailBytes;
    if (cold) {
      if (!pacerInstalled) {
        reader.setReadPacer(COLD_CHARGE_CHUNK_BYTES, this::paceColdChunk);
        pacerInstalled = true;
      }
    } else {
      clearPacer();
      if (pendingColdBytes > 0L) {
        // Transitioned from cold historical segments into the hot tail; settle remaining cold debt.
        flushColdCharge();
      }
    }
    return cold;
  }

  private void paceColdChunk(final int chunkBytes) {
    if (chunkBytes <= 0) {
      return;
    }
    pacedBytesInCurrentEntry += chunkBytes;
    pendingColdBytes += chunkBytes;
    if (pendingColdBytes >= COLD_CHARGE_CHUNK_BYTES) {
      flushColdCharge();
    }
  }

  private void accountEntryRead(final int entryBytes, final boolean cold) {
    if (readRateLimiter.isUnlimited() || entryBytes <= 0) {
      return;
    }
    cachedBytesUntilEnd = Math.max(0L, cachedBytesUntilEnd - entryBytes);
    bytesReadSinceRefresh += entryBytes;
    if (cold) {
      final int unpacedBytes = Math.max(0, entryBytes - pacedBytesInCurrentEntry);
      if (unpacedBytes > 0) {
        pendingColdBytes += unpacedBytes;
        if (pendingColdBytes >= COLD_CHARGE_CHUNK_BYTES) {
          flushColdCharge();
        }
      }
    }
  }

  private void clearPacer() {
    if (pacerInstalled) {
      reader.setReadPacer(0, null);
      pacerInstalled = false;
    }
  }

  private void invalidateDistanceCache() {
    cachedBytesUntilEnd = -1L;
    bytesReadSinceRefresh = 0L;
  }

  private void flushColdCharge() {
    if (pendingColdBytes <= 0L) {
      return;
    }
    final long toCharge = pendingColdBytes;
    pendingColdBytes = 0L;
    try {
      readRateLimiter.acquire(toCharge);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      final var interrupted =
          new InterruptedIOException("Interrupted while rate-limiting cold journal read");
      interrupted.initCause(e);
      throw new UncheckedIOException(interrupted);
    }
  }

  private record AdaptedRecord(
      long index,
      long asqn,
      long checksum,
      DirectBuffer data,
      DirectBuffer serializedRecord,
      int size)
      implements JournalRecord {}
}
