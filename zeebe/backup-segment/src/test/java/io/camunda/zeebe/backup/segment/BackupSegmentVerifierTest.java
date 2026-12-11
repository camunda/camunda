/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

final class BackupSegmentVerifierTest {

  @Test
  void shouldVerifyEntriesMatchingTheirFooter() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(2, 0, 3, 1, 0), 7, 40);
    final var footer = footerOf(entries);
    final var verifier = new BackupSegmentVerifier(footer);

    // when
    for (final var entry : entries) {
      verifier.verify(entry);
    }

    // then
    assertThatCode(verifier::verifyComplete).doesNotThrowAnyException();
    assertThat(verifier.lastPosition()).isEqualTo(45);
  }

  @Test
  void shouldRejectEntryNotStartingAtFooterFirstIndex() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1), 7, 40);
    final var verifier = new BackupSegmentVerifier(footerOf(entries));

    // when / then
    assertThatThrownBy(() -> verifier.verify(entries.get(1)))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("Expected entry index 7");
  }

  @Test
  void shouldRejectAsqnOtherThanFirstRecordPosition() throws IOException {
    // given
    final var valid = TestJournals.journal(List.of(2), 7, 40).getFirst();
    final var wrongAsqn = BackupSegmentEntry.create(7, 41, TestJournals.bytes(valid.data()));
    final var verifier = new BackupSegmentVerifier(footerOf(List.of(valid)));

    // when / then
    assertThatThrownBy(() -> verifier.verify(wrongAsqn))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("Expected ASQN 40");
  }

  @Test
  void shouldRejectApplicationEntryDeclaringOtherLowestPosition() throws IOException {
    // given
    final var entry = TestJournals.entryDeclaringPositions(7, 40, 2, 39, 41);
    final var verifier = new BackupSegmentVerifier(footerOf(List.of(entry)));

    // when / then
    assertThatThrownBy(() -> verifier.verify(entry))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("declare its record positions [40, 41], but it declares [39, 41]");
  }

  @Test
  void shouldRejectApplicationEntryDeclaringOtherHighestPosition() throws IOException {
    // given
    final var entry = TestJournals.entryDeclaringPositions(7, 40, 2, 40, 42);
    final var verifier = new BackupSegmentVerifier(footerOf(List.of(entry)));

    // when / then
    assertThatThrownBy(() -> verifier.verify(entry))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("declare its record positions [40, 41], but it declares [40, 42]");
  }

  @Test
  void shouldRejectGapBetweenRecordPositions() throws IOException {
    // given
    final var first = TestJournals.entryWithTimestamp(7, 40, 1_000L);
    final var afterGap = TestJournals.entryWithTimestamp(8, 42, 2_000L);
    final var footer =
        new BackupSegmentFooter(
            TestJournals.HISTORY,
            new IndexRange(7, 8),
            Optional.of(new PositionRange(40, 42)),
            OptionalLong.of(2_000L),
            1,
            0,
            BackupSegmentLevel.BROKER,
            BackupSegmentFooter.BODY_FORMAT_VERSION,
            BackupSegmentFooter.FORMAT_VERSION);
    final var verifier = new BackupSegmentVerifier(footer);
    verifier.verify(first);

    // when / then
    assertThatThrownBy(() -> verifier.verify(afterGap))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("consecutive record positions at index 8, but got 42 after 40");
  }

  @Test
  void shouldRejectRecordlessEntryWithAsqn() throws IOException {
    // given
    final var recordless = BackupSegmentEntry.create(7, 40, TestJournals.initialEntry());
    final var footer =
        new BackupSegmentFooter(
            TestJournals.HISTORY,
            new IndexRange(7, 7),
            Optional.empty(),
            OptionalLong.empty(),
            1,
            0,
            BackupSegmentLevel.BROKER,
            BackupSegmentFooter.BODY_FORMAT_VERSION,
            BackupSegmentFooter.FORMAT_VERSION);
    final var verifier = new BackupSegmentVerifier(footer);

    // when / then
    assertThatThrownBy(() -> verifier.verify(recordless))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("Expected ASQN -1");
  }

  @Test
  void shouldRejectBodyEndingBeforeFooterLastIndex() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1, 1), 7, 40);
    final var verifier = new BackupSegmentVerifier(footerOf(entries));
    verifier.verify(entries.get(0));
    verifier.verify(entries.get(1));

    // when / then
    assertThatThrownBy(verifier::verifyComplete)
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("as its footer declares");
  }

  @Test
  void shouldRejectBodyWhoseTimestampDisagreesWithFooter() throws IOException {
    // given
    final var entries = TestJournals.journal(List.of(1, 1), 7, 40);
    final var footer = footerOf(entries);
    final var verifier =
        new BackupSegmentVerifier(
            new BackupSegmentFooter(
                footer.historyId(),
                footer.indices(),
                footer.positions(),
                OptionalLong.of(footer.latestRecordTimestamp().orElseThrow() + 1),
                footer.bodyLength(),
                footer.metadataCrc32c(),
                footer.level(),
                footer.bodyFormatVersion(),
                footer.formatVersion()));
    for (final var entry : entries) {
      verifier.verify(entry);
    }

    // when / then
    assertThatThrownBy(verifier::verifyComplete)
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("latest timestamp");
  }

  @Test
  void shouldRejectEmptyBody() throws IOException {
    // given
    final var verifier =
        new BackupSegmentVerifier(footerOf(TestJournals.journal(List.of(1), 7, 40)));

    // when / then
    assertThatThrownBy(verifier::verifyComplete)
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("holds none");
  }

  private static BackupSegmentFooter footerOf(final List<BackupSegmentEntry> entries)
      throws IOException {
    final var bytes = TestJournals.write(entries, BackupSegmentLevel.BROKER, 1024);
    return BackupSegmentFooter.decode(bytes);
  }
}
