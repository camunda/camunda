/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.clustering;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.system.configuration.DataCfg;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.awaitility.Awaitility;

/** Reads and damages the journal segment files of a broker's partition. */
final class JournalSegmentFiles {

  private JournalSegmentFiles() {}

  /** Returns the segments that contain data, oldest first; the last one is being appended to. */
  static List<Path> writtenSegmentsOf(final TestStandaloneBroker broker, final int partitionId) {
    final var partitionDirectory =
        broker
            .getWorkingDirectory()
            .resolve(DataCfg.DEFAULT_DIRECTORY)
            .resolve(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
            .resolve("partitions")
            .resolve(String.valueOf(partitionId));
    try (final var files = Files.list(partitionDirectory)) {
      return files
          .filter(file -> file.toString().endsWith(".log"))
          .filter(file -> endOfData(file) > 0)
          .sorted(Comparator.comparingLong(JournalSegmentFiles::segmentId))
          .toList();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static long segmentId(final Path segment) {
    final var name = segment.getFileName().toString();
    return Long.parseLong(
        name.substring(name.lastIndexOf('-') + 1, name.length() - ".log".length()));
  }

  /**
   * Returns the offset after the last non-zero byte. Segments are pre-allocated with zeros, so this
   * is at most the end of the last appended entry; an entry may itself end in zero padding.
   */
  static long endOfData(final Path segment) {
    try {
      final byte[] bytes = Files.readAllBytes(segment);
      int end = bytes.length;
      while (end > 0 && bytes[end - 1] == 0) {
        end--;
      }
      return end;
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Waits until the segment grew beyond {@code from} and no longer grows, and returns where its
   * data ends. Zeroing while the broker appends would cut an entry in half, which fails its
   * checksum instead of making it look like the end of the log.
   */
  static long awaitAppendsStopped(final Path segment, final long from) {
    final var previousEnd = new AtomicLong(from);
    return Awaitility.await("broker appended new entries, and appends no more")
        .pollInterval(Duration.ofMillis(500))
        .atMost(Duration.ofSeconds(30))
        .until(
            () -> {
              final long end = endOfData(segment);
              return previousEnd.getAndSet(end) == end ? end : from;
            },
            end -> end > from);
  }

  /** Writes through the file, not the broker's mapping, which then reads the zeros back. */
  static void zero(final Path segment, final long from, final long until) throws IOException {
    try (final var channel = FileChannel.open(segment, StandardOpenOption.WRITE)) {
      final var zeros = ByteBuffer.allocate(Math.toIntExact(until - from));
      while (zeros.hasRemaining()) {
        channel.write(zeros, from + zeros.position());
      }
      channel.force(false);
    }
  }
}
