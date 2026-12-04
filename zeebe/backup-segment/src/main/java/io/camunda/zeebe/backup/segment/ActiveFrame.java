/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import com.github.luben.zstd.ZstdOutputStreamNoFinalizer;
import io.camunda.zeebe.backup.segment.BackupSegmentMetadata.FrameIndexEntry;
import java.io.IOException;
import java.util.OptionalLong;
import org.agrona.DirectBuffer;

/**
 * One-shot lifecycle object for a single zstd frame being streamed into a {@code .seg} body.
 * Terminated exactly once by {@link #finish()} or {@link #abort()} and never reused.
 */
final class ActiveFrame {

  /** 2^23 bytes = 8 MiB maximum zstd decompression window. */
  static final int WINDOW_LOG = 23;

  private static final int COMPRESSION_LEVEL = 3;

  private final CountingOutputStream out;
  private final ZstdOutputStreamNoFinalizer zstd;
  private final EntryCodec.Writer entryWriter;
  private final long startOffset;
  private long firstPosition = -1;
  private long uncompressedBytes;
  private boolean closed;

  private ActiveFrame(
      final CountingOutputStream out,
      final ZstdOutputStreamNoFinalizer zstd,
      final EntryCodec.Writer entryWriter,
      final long startOffset) {
    this.out = out;
    this.zstd = zstd;
    this.entryWriter = entryWriter;
    this.startOffset = startOffset;
  }

  static ActiveFrame open(final CountingOutputStream out, final EntryCodec.Writer entryWriter)
      throws IOException {
    final long startOffset = out.bytesWritten();
    final var zstd = new ZstdOutputStreamNoFinalizer(out);
    try {
      zstd.setLevel(COMPRESSION_LEVEL);
      zstd.setChecksum(true);
      zstd.setWindowLog(WINDOW_LOG);
      return new ActiveFrame(out, zstd, entryWriter, startOffset);
    } catch (final IOException | RuntimeException e) {
      out.discard();
      try {
        zstd.closeWithoutClosingParentStream();
      } catch (final IOException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    }
  }

  /**
   * Writes one validated entry whose first record position is {@code entryFirstPosition}, or {@code
   * -1} if it holds no records.
   */
  void write(
      final long checksum, final DirectBuffer serializedRecord, final long entryFirstPosition)
      throws IOException {
    uncompressedBytes += entryWriter.write(zstd, checksum, serializedRecord);
    if (firstPosition < 0) {
      firstPosition = entryFirstPosition;
    }
  }

  boolean hasReachedLimit(final int maxFrameBytes) {
    return uncompressedBytes >= maxFrameBytes;
  }

  FrameIndexEntry finish() throws IOException {
    closed = true;
    zstd.closeWithoutClosingParentStream();
    return new FrameIndexEntry(
        firstPosition < 0 ? OptionalLong.empty() : OptionalLong.of(firstPosition), startOffset);
  }

  void abort() {
    if (closed) {
      return;
    }
    closed = true;
    out.discard();
    try {
      zstd.closeWithoutClosingParentStream();
    } catch (final IOException ignored) {
      // Best-effort native compressor cleanup on failure/abort path.
    }
  }
}
