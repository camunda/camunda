/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class BackupSegmentTest {

  private BackupSegment segment;
  private long lastIndex;

  @BeforeEach
  void openSegment() throws IOException {
    final var object =
        TestJournals.write(
            TestJournals.journal(List.of(1, 1, 1), 10, 100), BackupSegmentLevel.ROLLUP, 1_000);
    segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    lastIndex = segment.footer().indices().last();
  }

  @Test
  void shouldVerifyMatchingKeyAndLogId() {
    // given
    final var key = BackupSegmentKey.random(TestJournals.LOG_ID, TestJournals.HISTORY, lastIndex);

    // when / then
    assertThatCode(() -> segment.verifyIdentity(key, TestJournals.LOG_ID))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldRejectKeyWithOtherHistory() {
    // given
    final var key = BackupSegmentKey.random(TestJournals.LOG_ID, UUID.randomUUID(), lastIndex);

    // when / then
    assertThatThrownBy(() -> segment.verifyIdentity(key, TestJournals.LOG_ID))
        .isInstanceOf(BackupSegmentException.class)
        .hasMessageContaining("does not match key");
  }

  @Test
  void shouldRejectKeyWithOtherLastIndex() {
    // given
    final var key =
        BackupSegmentKey.random(TestJournals.LOG_ID, TestJournals.HISTORY, lastIndex + 1);

    // when / then
    assertThatThrownBy(() -> segment.verifyIdentity(key, TestJournals.LOG_ID))
        .isInstanceOf(BackupSegmentException.class)
        .hasMessageContaining("does not match key");
  }

  @Test
  void shouldRejectOtherLogId() {
    // given
    final var otherLog = new LogId("other", "tenant", 3);
    final var key = BackupSegmentKey.random(otherLog, TestJournals.HISTORY, lastIndex);

    // when / then
    assertThatThrownBy(() -> segment.verifyIdentity(key, otherLog))
        .isInstanceOf(BackupSegmentException.class)
        .hasMessageContaining("instead of");
  }
}
