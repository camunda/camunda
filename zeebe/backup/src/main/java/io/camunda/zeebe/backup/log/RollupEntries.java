/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import io.camunda.zeebe.backup.log.BackupLogRollup.Input;
import io.camunda.zeebe.backup.log.BackupLogRollup.RunTooLargeException;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryCursor;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryView;
import io.camunda.zeebe.backup.segment.BackupSegmentException.Corrupt;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentVerifier;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Reads the entries of several downloaded segments as one continuous log and writes them to a
 * rollup.
 *
 * <p>Segments can overlap, for example when two leaders uploaded the same entries. Such entries are
 * written once, after checking that all copies are identical.
 */
final class RollupEntries implements AutoCloseable {
  /** The bodies of all segments, one after the other. */
  private final Path bodies;

  private final InputStream stream;
  private final Iterator<Input> remaining;
  private BackupSegmentEntryCursor entries;
  private BackupSegmentVerifier verifier;
  private Input current;
  private long offset;
  private long decoded;

  /** The segment read so far that reaches furthest, which later segments may overlap with. */
  private Input covering;

  private long coveringOffset;
  private long coveringBytes;
  private long remainingBytes;
  private boolean recordlessTail;

  RollupEntries(
      final Path bodies, final InputStream stream, final List<Input> run, final long decodedBytes)
      throws IOException {
    remainingBytes = decodedBytes;
    this.bodies = bodies;
    remaining = run.iterator();
    current = remaining.next();
    covering = current;
    verifier = new BackupSegmentVerifier(current.footer());
    this.stream = stream;
    entries = BackupSegment.openEntries(stream, current.footer());
  }

  /**
   * Writes the next frame of the rollup. Returns the footer once all entries are written, or {@code
   * null} if there are more.
   */
  @Nullable BackupSegmentFooter writeFrame(final BackupSegmentWriter writer) throws IOException {
    int bytes = 0;
    while (bytes < BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES) {
      final var entry = next();
      if (entry == null) {
        final var footer = writer.finish();
        if (recordlessTail && footer.positions().isPresent()) {
          throw new Corrupt("Positioned rollup would end on a recordless entry");
        }
        return footer;
      }
      recordlessTail = entry.asqn() < 0;
      bytes += BackupSegmentWriter.ENTRY_HEADER_LENGTH + entry.serializedRecord().capacity();
      try {
        writer.append(entry);
      } catch (final IllegalArgumentException e) {
        throw new Corrupt(
            "Entry %d in %s does not follow the previous segment"
                .formatted(entry.index(), current.key()),
            e);
      }
    }
    return null;
  }

  /** Returns the next entry not returned before, or {@code null} at the end of the last segment. */
  private @Nullable BackupSegmentEntryView next() throws IOException {
    while (true) {
      final var entry = read();
      if (entry != null) {
        return entry;
      }
      verifier.verifyComplete();
      if (!remaining.hasNext()) {
        return null;
      }
      entries.close();
      if (current.last() >= covering.last()) {
        covering = current;
        coveringOffset = offset;
        coveringBytes = decoded;
      }
      offset += current.footer().bodyLength();
      current = remaining.next();
      decoded = 0;
      entries = BackupSegment.openEntries(stream, current.footer());
      verifier = new BackupSegmentVerifier(current.footer());
      if (current.first() <= covering.last()) {
        compareOverlap();
      }
    }
  }

  /**
   * Skips the entries of the current segment that were already read, checking they are identical.
   */
  private void compareOverlap() throws IOException {
    // We may not need the whole segment again, but the decoder reads ahead, so count all of it.
    charge(coveringBytes);
    try (final var previous = Files.newInputStream(bodies)) {
      previous.skipNBytes(coveringOffset);
      try (final var original = BackupSegment.openEntries(previous, covering.footer())) {
        final long last = Math.min(current.last(), covering.last());
        for (long index = covering.first(); ; index++) {
          final var expected = original.next();
          if (expected == null) {
            throw new Corrupt("Missing entry at index " + index);
          }
          if (index >= current.first()) {
            final var duplicate = read();
            if (duplicate == null
                || !expected.serializedRecord().equals(duplicate.serializedRecord())) {
              throw new Corrupt(
                  "Conflicting rollup entries at index " + index + " in " + current.key());
            }
          }
          if (index == last) {
            break;
          }
        }
      }
    }
  }

  private @Nullable BackupSegmentEntryView read() throws IOException {
    final var entry = entries.next();
    if (entry != null) {
      final int bytes =
          BackupSegmentWriter.ENTRY_HEADER_LENGTH + entry.serializedRecord().capacity();
      charge(bytes);
      decoded += bytes;
      verifier.verify(entry);
    }
    return entry;
  }

  /** Counts decoded bytes, failing once the limit is exceeded. */
  private void charge(final long bytes) throws IOException {
    remainingBytes -= bytes;
    if (remainingBytes < 0) {
      throw new RunTooLargeException("Exceeded the limit of decoded bytes");
    }
  }

  @Override
  public void close() throws IOException {
    entries.close();
  }
}
