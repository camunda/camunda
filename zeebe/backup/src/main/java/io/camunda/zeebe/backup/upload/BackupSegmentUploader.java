/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static io.camunda.zeebe.backup.upload.JournalHeadMovedException.seekExactly;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupSegmentMetadataKeys;
import io.camunda.zeebe.backup.log.MarkerIndex;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentLevel;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.LogUploader.Options;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.log.format.RaftEntry;
import io.camunda.zeebe.log.format.RaftEntryReader;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.UUID;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Stages the next committed journal entries as one {@code .seg} object and uploads it. The object
 * ends on an application entry once it reaches {@link Options#maxObjectBytes()} (or unconditionally
 * at twice that size or the frame index budget). Trailing non-application entries are left to the
 * next, recordless object.
 *
 * <p>Each frame is compressed inside one {@link BackupCompressor#compress} call, never across
 * journal reads or store I/O, and staged objects spill to {@code scratchDirectory} above {@link
 * Options#spillThresholdBytes()}, so heap and native zstd memory stay bounded.
 */
final class BackupSegmentUploader {

  /**
   * Entry header {@link BackupSegmentWriter} writes before each serialized record, so each frame
   * batch reaches {@code maxFrameBytes} on the same entry as the writer and no zstd frame stays
   * open after a {@link BackupCompressor#compress} call returns.
   */
  private static final int ENTRY_FRAME_OVERHEAD_BYTES = BackupSegmentWriter.ENTRY_HEADER_LENGTH;

  // At 16 bytes per v1 frame, this leaves over 750 KiB of the 16 MiB metadata block for
  // the directory, identity (two u16-length strings), gap marker and 9,236-byte marker index.
  private static final long MAX_FRAMES_PER_OBJECT = 1_000_000L;

  private final ObjectStore objectStore;
  private final BackupCompressor compressor;
  private final Path scratchDirectory;
  private final Options options;
  private final RaftEntryReader raftEntryReader = new RaftEntryReader();

  BackupSegmentUploader(
      final ObjectStore objectStore,
      final BackupCompressor compressor,
      final Path scratchDirectory,
      final Options options) {
    this.objectStore = objectStore;
    this.compressor = compressor;
    this.scratchDirectory = scratchDirectory;
    this.options = options;
  }

  /**
   * Uploads the entries from {@code firstIndex}, where {@code reader} is positioned, up to at most
   * {@code targetIndex} as one object, leaving {@code reader} at the first entry not uploaded.
   *
   * @param nonContiguousSince the index the latest gap of the uploaded log is bounded by, recorded
   *     in the object's {@link BackupSegmentMetadataKeys#NON_CONTIGUOUS} marker, or empty if the
   *     log is contiguous
   * @throws JournalHeadMovedException if the reader skips entries or can no longer seek back
   */
  UploadedSegment upload(
      final JournalReader reader,
      final long firstIndex,
      final long targetIndex,
      final LogId logId,
      final UUID historyId,
      final OptionalLong nonContiguousSince)
      throws IOException {
    var writerOptions =
        BackupSegmentWriter.Options.DEFAULT
            .withLevel(BackupSegmentLevel.BROKER)
            .withMaxFrameBytes(options.maxFrameBytes());
    if (nonContiguousSince.isPresent()) {
      final byte[] marker =
          ByteBuffer.allocate(Long.BYTES).putLong(nonContiguousSince.getAsLong()).array();
      writerOptions =
          writerOptions.withExtraMetadata(Map.of(BackupSegmentMetadataKeys.NON_CONTIGUOUS, marker));
    }

    try (final var staging = new StagingBuffer(scratchDirectory, options.spillThresholdBytes());
        final var writer =
            BackupSegmentWriter.open(staging, logId, historyId, writerOptions, new MarkerIndex())) {
      final var footer = writeFrames(new ObjectEntries(reader, firstIndex, targetIndex), writer);
      final String key = BackupSegmentKey.random(logId, historyId, footer.indices().last()).key();
      PacedJournalReader.settlePacing(reader);
      staging.uploadTo(objectStore, key);
      return new UploadedSegment(key, footer, staging.size());
    }
  }

  private BackupSegmentFooter writeFrames(
      final ObjectEntries entries, final BackupSegmentWriter writer) throws IOException {
    while (true) {
      // Borrow the first record and pay for cold reads (including prior lookahead) before
      // reserving heap. Reads inside the frame only accumulate debt.
      final var first = entries.next();
      if (first == null) {
        return compressor.compress(writer::finish);
      }
      PacedJournalReader.settlePacing(entries.reader);
      final var footer = compressor.withRawFrameBuffer(() -> writeFrame(entries, first, writer));
      if (footer != null) {
        return footer;
      }
    }
  }

  private @Nullable BackupSegmentFooter writeFrame(
      final ObjectEntries entries, final JournalRecord first, final BackupSegmentWriter writer)
      throws IOException {
    // Before each append encoded bytes < F (maxFrameBytes); one record of at most R bytes
    // can overshoot. Across 2C raw frame permits, copied payload <= 2C * (F - 1 + R) bytes.
    final List<UnsafeBuffer> batch = new ArrayList<>();
    long encodedBytes = 0L;
    for (var record = first; record != null; record = entries.next()) {
      final var serialized = record.serializedRecord();
      final byte[] copy = new byte[serialized.capacity()];
      serialized.getBytes(0, copy);
      batch.add(new UnsafeBuffer(copy));
      encodedBytes += (long) ENTRY_FRAME_OVERHEAD_BYTES + copy.length;
      if (encodedBytes >= options.maxFrameBytes()) {
        return compressBatch(writer, batch, entries.atEnd());
      }
    }
    return compressBatch(writer, batch, true);
  }

  private static JournalRecord nextExpected(final JournalReader reader, final long expectedIndex) {
    final var record = reader.next();
    if (record.index() != expectedIndex) {
      throw new JournalHeadMovedException(expectedIndex, record.index());
    }
    return record;
  }

  /**
   * Encodes {@code batch} into the writer on a {@link BackupCompressor} worker. The batch reaches
   * {@link Options#maxFrameBytes()} on its last entry (or finishes the object), so the frame opened
   * by this call is also closed by it and no native zstd frame outlives the compression permit.
   */
  private @Nullable BackupSegmentFooter compressBatch(
      final BackupSegmentWriter writer, final List<UnsafeBuffer> batch, final boolean finishObject)
      throws IOException {
    return compressor.compress(
        () -> {
          for (final var entry : batch) {
            writer.append(entry);
          }
          return finishObject ? writer.finish() : null;
        });
  }

  /** A single object's committed entries, excluding any trailing non-application run. */
  private final class ObjectEntries {
    private final JournalReader reader;
    private final long targetIndex;
    private long expectedIndex;
    private long rawBytes;
    // Every frame except the last consumes at least maxFrameBytes of encoded entries.
    private long remainingEncodedBytes = MAX_FRAMES_PER_OBJECT * options.maxFrameBytes();
    private boolean hasApplication;
    private long replayThrough = -1L;

    private ObjectEntries(
        final JournalReader reader, final long firstIndex, final long targetIndex) {
      this.reader = reader;
      expectedIndex = firstIndex;
      this.targetIndex = targetIndex;
    }

    private boolean atEnd() {
      return replayThrough >= 0
          ? expectedIndex > replayThrough
          : expectedIndex > targetIndex || reachedLimit(options.maxObjectBytes());
    }

    private boolean reachedLimit(final long rawByteLimit) {
      return rawBytes >= rawByteLimit || remainingEncodedBytes <= 0;
    }

    private void countBytes(final JournalRecord record) {
      final int size = record.serializedRecord().capacity();
      rawBytes += size;
      remainingEncodedBytes -= (long) ENTRY_FRAME_OVERHEAD_BYTES + size;
    }

    private @Nullable JournalRecord next() {
      while (!atEnd()) {
        if (rawBytes == 0 || replayThrough >= 0) {
          // The first entry and replay entries were already observed. Check for compaction.
          if (!LogUploader.hasEntryAt(reader, expectedIndex)) {
            throw new IllegalStateException(
                "Missing committed journal entry at index " + expectedIndex);
          }
        } else if (!reader.hasNext()) {
          return null;
        }
        final var record = nextExpected(reader, expectedIndex);
        if (replayThrough < 0) {
          countBytes(record);
          if (raftEntryReader.read(record.data()) instanceof RaftEntry.Application) {
            hasApplication = true;
          } else if (hasApplication) {
            // Find the final cut once. Seeking per run rechecks the same sparse-index prefix.
            replayThrough = findLastApplication();
            seekExactly(reader, expectedIndex);
            continue;
          }
        }
        expectedIndex++;
        return record;
      }
      return null;
    }

    private long findLastApplication() {
      long lastApplication = expectedIndex - 1;
      long index = expectedIndex + 1;
      while (!reachedLimit(options.maxObjectBytes() * 2L)
          && index <= targetIndex
          && reader.hasNext()) {
        final var record = nextExpected(reader, index);
        countBytes(record);
        if (raftEntryReader.read(record.data()) instanceof RaftEntry.Application) {
          lastApplication = index;
          if (rawBytes >= options.maxObjectBytes()) {
            break;
          }
        }
        index++;
      }
      return lastApplication;
    }
  }

  /** An uploaded object: its key, footer, and compressed size. */
  record UploadedSegment(String key, BackupSegmentFooter footer, long compressedBytes) {}
}
