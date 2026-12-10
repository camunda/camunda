/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal.file;

import io.camunda.zeebe.journal.record.JournalRecordReaderUtil;
import io.camunda.zeebe.journal.record.SBESerializer;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** Damages records of a segment file, also while a journal has the segment mapped. */
final class JournalCorruption {

  private JournalCorruption() {}

  /**
   * Zeroes the record at the given index, so it reads back as the end of the written data.
   *
   * @param firstIndex the index of the first record in the segment file
   */
  static void zeroRecord(final Path segmentFile, final long firstIndex, final long index)
      throws IOException {
    final var record = locate(segmentFile, firstIndex, index);
    write(segmentFile, record.start(), new byte[record.end() - record.start()]);
  }

  /**
   * Flips the last byte of the record at the given index, so its checksum fails.
   *
   * @param firstIndex the index of the first record in the segment file
   */
  static void corruptRecordData(final Path segmentFile, final long firstIndex, final long index)
      throws IOException {
    final var record = locate(segmentFile, firstIndex, index);
    final var lastByte = Files.readAllBytes(segmentFile)[record.end() - 1];
    write(segmentFile, record.end() - 1, new byte[] {(byte) ~lastByte});
  }

  /**
   * Overwrites the record at the target index with a copy of the one at the source index, so it
   * passes its checksum but carries the wrong index. Both records must have the same length.
   *
   * @param firstIndex the index of the first record in the segment file
   */
  static void copyRecord(
      final Path segmentFile, final long firstIndex, final long sourceIndex, final long targetIndex)
      throws IOException {
    final var source = locate(segmentFile, firstIndex, sourceIndex);
    final var target = locate(segmentFile, firstIndex, targetIndex);
    if (source.end() - source.start() != target.end() - target.start()) {
      throw new AssertionError(
          "Expected records %d and %d to have the same length".formatted(sourceIndex, targetIndex));
    }
    final var bytes = Files.readAllBytes(segmentFile);
    write(segmentFile, target.start(), Arrays.copyOfRange(bytes, source.start(), source.end()));
  }

  private static RecordRange locate(final Path segmentFile, final long firstIndex, final long index)
      throws IOException {
    final var buffer = ByteBuffer.wrap(Files.readAllBytes(segmentFile));
    buffer.position(SegmentDescriptorSerializer.currentEncodingLength());

    final var recordReader = new JournalRecordReaderUtil(new SBESerializer());
    long expectedIndex = firstIndex;
    while (FrameUtil.hasValidVersion(buffer)) {
      final int start = buffer.position();
      FrameUtil.readVersion(buffer); // the reader starts after the version byte
      final var record = recordReader.read(buffer, expectedIndex, FrameUtil.getLength());
      if (record.index() == index) {
        return new RecordRange(start, buffer.position());
      }
      expectedIndex++;
    }

    throw new AssertionError("Expected to find record %d in %s".formatted(index, segmentFile));
  }

  private static void write(final Path segmentFile, final int position, final byte[] bytes)
      throws IOException {
    try (final var channel = FileChannel.open(segmentFile, StandardOpenOption.WRITE)) {
      final var buffer = ByteBuffer.wrap(bytes);
      while (buffer.hasRemaining()) {
        channel.write(buffer, position + buffer.position());
      }
    }
  }

  private record RecordRange(int start, int end) {}
}
