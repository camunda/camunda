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
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Stages the next committed journal entries as one {@code .seg} object and uploads it. The object
 * ends on an application entry once it reaches {@link Options#maxObjectBytes()} (or at twice that
 * size regardless); non-application entries after its last application entry are left to the next,
 * recordless object.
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
   *     in the object's {@link LogUploader#METADATA_KEY_NON_CONTIGUOUS} marker, or empty if the log
   *     is contiguous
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
          writerOptions.withExtraMetadata(Map.of(LogUploader.METADATA_KEY_NON_CONTIGUOUS, marker));
    }

    try (final var staging = new StagingBuffer(scratchDirectory, options.spillThresholdBytes());
        final var writer = BackupSegmentWriter.open(staging, logId, historyId, writerOptions)) {
      final BackupSegmentFooter footer = writeFrames(reader, firstIndex, targetIndex, writer);
      final String key = BackupSegmentKey.random(logId, historyId, footer.indices().last()).key();
      staging.uploadTo(objectStore, key);
      return new UploadedSegment(key, footer, staging.size());
    }
  }

  private BackupSegmentFooter writeFrames(
      final JournalReader reader,
      final long firstIndex,
      final long targetIndex,
      final BackupSegmentWriter writer)
      throws IOException {
    final List<BufferedEntry> frameBatch = new ArrayList<>();
    final List<BufferedEntry> trailingNonApp = new ArrayList<>();
    long batchEncodedBytes = 0L;
    long objectRawBytes = 0L;
    boolean sawApplicationEntry = false;
    final long hardObjectCap = options.maxObjectBytes() * 2L;
    long expectedIndex = firstIndex;

    while (reader.hasNext() && reader.getNextIndex() <= targetIndex) {
      final JournalRecord record = reader.next();
      if (record.index() != expectedIndex) {
        // The reader skipped entries, e.g. because compaction removed them while reading.
        throw new JournalHeadMovedException(expectedIndex, record.index());
      }
      expectedIndex++;
      final var serialized = record.serializedRecord();
      final int serializedLen = serialized.capacity();
      final byte[] copy = new byte[serializedLen];
      serialized.getBytes(0, copy);
      final boolean isApplication =
          raftEntryReader.read(record.data()) instanceof RaftEntry.Application;
      final var buffered = new BufferedEntry(record.index(), new UnsafeBuffer(copy));
      objectRawBytes += serializedLen;

      if (sawApplicationEntry && !isApplication) {
        // Held aside until another application entry keeps them inside this object, or the object
        // ends before them.
        trailingNonApp.add(buffered);
      } else {
        for (final BufferedEntry held : trailingNonApp) {
          frameBatch.add(held);
          batchEncodedBytes +=
              (long) ENTRY_FRAME_OVERHEAD_BYTES + held.serializedRecord().capacity();
          if (batchEncodedBytes >= options.maxFrameBytes()) {
            compressBatch(writer, frameBatch, false);
            frameBatch.clear();
            batchEncodedBytes = 0L;
          }
        }
        trailingNonApp.clear();
        frameBatch.add(buffered);
        batchEncodedBytes += (long) ENTRY_FRAME_OVERHEAD_BYTES + serializedLen;
        sawApplicationEntry |= isApplication;
      }

      final boolean reachedEnd = !reader.hasNext() || reader.getNextIndex() > targetIndex;
      final boolean reachedSizeCap = objectRawBytes >= options.maxObjectBytes();
      if (reachedEnd
          || (reachedSizeCap && (isApplication || !sawApplicationEntry))
          || objectRawBytes >= hardObjectCap) {
        if (!trailingNonApp.isEmpty()) {
          seekExactly(reader, trailingNonApp.getFirst().index());
        }
        return Objects.requireNonNull(compressBatch(writer, frameBatch, true));
      }

      if (batchEncodedBytes >= options.maxFrameBytes()) {
        compressBatch(writer, frameBatch, false);
        frameBatch.clear();
        batchEncodedBytes = 0L;
      }
    }

    throw new IllegalStateException(
        "Chunk upload entered without any readable committed entries up to index " + targetIndex);
  }

  /**
   * Encodes {@code batch} into the writer on a {@link BackupCompressor} worker. The batch reaches
   * {@link Options#maxFrameBytes()} on its last entry (or finishes the object), so the frame opened
   * by this call is also closed by it and no native zstd frame outlives the compression permit.
   */
  private @Nullable BackupSegmentFooter compressBatch(
      final BackupSegmentWriter writer, final List<BufferedEntry> batch, final boolean finishObject)
      throws IOException {
    return compressor.compress(
        () -> {
          for (final BufferedEntry entry : batch) {
            writer.append(entry.serializedRecord());
          }
          return finishObject ? writer.finish() : null;
        });
  }

  /** An uploaded object: its key, footer, and compressed size. */
  record UploadedSegment(String key, BackupSegmentFooter footer, long compressedBytes) {}

  private record BufferedEntry(long index, UnsafeBuffer serializedRecord) {}
}
