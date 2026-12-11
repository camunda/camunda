/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import io.camunda.zeebe.log.format.MalformedLogEntryException;
import io.camunda.zeebe.log.format.RaftEntry;
import io.camunda.zeebe.log.format.RaftEntryReader;
import java.util.Objects;

/**
 * Verifies the entries read from one {@code .seg} body against the rules the writer enforces and
 * against the object's {@link BackupSegmentFooter}.
 *
 * <p>Call {@link #verify(BackupSegmentEntryView)} for every entry in body order, then {@link
 * #verifyComplete()} once the body has been read to its end. Each entry must directly follow the
 * previous one starting at {@code footer.indices().first()}, hold valid Raft entry bytes whose
 * record positions are non-negative and consecutive, and carry an ASQN equal to its first record
 * position, or {@code -1} if it holds no records. An application entry's own lowest and highest
 * position must equal its first and last record position. Once complete, the verified indices,
 * positions, and latest record timestamp must equal the footer's exactly. Instances are single-use
 * and not thread-safe.
 */
public final class BackupSegmentVerifier {

  private final BackupSegmentFooter footer;
  private final SegmentCoverage coverage =
      new SegmentCoverage(SegmentCoverage.PositionOrder.CONSECUTIVE);
  private final RaftEntryReader raftEntryReader = new RaftEntryReader();

  public BackupSegmentVerifier(final BackupSegmentFooter footer) {
    this.footer = Objects.requireNonNull(footer, "footer");
  }

  /** Verifies the next entry of the body. */
  public void verify(final BackupSegmentEntryView entry) throws BackupSegmentException.Corrupt {
    Objects.requireNonNull(entry, "entry");
    final long expectedIndex =
        coverage.isEmpty() ? footer.indices().first() : coverage.indices().last() + 1;
    if (entry.index() != expectedIndex || entry.index() > footer.indices().last()) {
      throw new BackupSegmentException.Corrupt(
          "Expected entry index %d within the footer's %s, but got %d"
              .formatted(expectedIndex, footer.indices(), entry.index()));
    }
    try {
      coverage.validate(entry.index(), entry.data());
      verifyApplicationBounds(entry);
    } catch (final IllegalArgumentException | MalformedLogEntryException e) {
      throw new BackupSegmentException.Corrupt(
          "Invalid entry at index %d: %s".formatted(entry.index(), e.getMessage()), e);
    } finally {
      coverage.reset();
      raftEntryReader.reset();
    }
    if (entry.asqn() != coverage.pendingFirstPosition()) {
      throw new BackupSegmentException.Corrupt(
          "Expected ASQN %d (the first record position) at index %d, but got %d"
              .formatted(coverage.pendingFirstPosition(), entry.index(), entry.asqn()));
    }
    coverage.commit();
  }

  /**
   * Requires an application entry's own lowest and highest position, which the journal and Raft
   * rely on, to equal the first and last position of the records it carries.
   */
  private void verifyApplicationBounds(final BackupSegmentEntryView entry) {
    if (raftEntryReader.read(entry.data()) instanceof final RaftEntry.Application application
        && (application.lowestPosition() != coverage.pendingFirstPosition()
            || application.highestPosition() != coverage.pendingLastPosition())) {
      throw new IllegalArgumentException(
          "Expected the application entry to declare its record positions [%d, %d], but it declares [%d, %d]"
              .formatted(
                  coverage.pendingFirstPosition(),
                  coverage.pendingLastPosition(),
                  application.lowestPosition(),
                  application.highestPosition()));
    }
  }

  /** The last record position verified so far, or {@code -1} if no verified entry held records. */
  public long lastPosition() {
    return coverage.positions().map(PositionRange::last).orElse(-1L);
  }

  /** Verifies that the entries read so far cover exactly what the footer declares. */
  public void verifyComplete() throws BackupSegmentException.Corrupt {
    if (coverage.isEmpty()) {
      throw new BackupSegmentException.Corrupt(
          "Expected entries %s, but the body holds none".formatted(footer.indices()));
    }
    if (!coverage.indices().equals(footer.indices())
        || !coverage.positions().equals(footer.positions())
        || !coverage.latestRecordTimestamp().equals(footer.latestRecordTimestamp())) {
      throw new BackupSegmentException.Corrupt(
          "Expected the body to cover indices %s, positions %s, latest timestamp %s as its footer declares, but it covers %s, %s, %s"
              .formatted(
                  footer.indices(),
                  footer.positions(),
                  footer.latestRecordTimestamp(),
                  coverage.indices(),
                  coverage.positions(),
                  coverage.latestRecordTimestamp()));
    }
  }
}
