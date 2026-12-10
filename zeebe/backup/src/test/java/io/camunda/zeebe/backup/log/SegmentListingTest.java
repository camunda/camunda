/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import static io.camunda.zeebe.backup.log.TestBackupLog.LOG_ID;
import static io.camunda.zeebe.backup.log.TestBackupLog.entries;
import static io.camunda.zeebe.backup.log.TestBackupLog.put;
import static io.camunda.zeebe.backup.segment.BackupSegmentLevel.BROKER;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.log.SegmentListing.CandidateCheck;
import io.camunda.zeebe.backup.log.SegmentListing.Selection;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class SegmentListingTest {

  private static final UUID HISTORY = UUID.fromString("01960000-0000-7000-8000-000000000000");

  private final InMemoryObjectStore store = new InMemoryObjectStore();

  @Test
  void shouldOfferObjectStartingFirstAsNextAvailableAfterGap() {
    // given - entries 81 to 85 were never uploaded; an object ending first starts later than a
    // wider one ending after it
    final var log = entries(86, 86, 25, 0);
    put(store, HISTORY, log.subList(5, 15), BROKER);
    final var wider = put(store, HISTORY, log, BROKER);
    final var reader = new RetryingObjectReader(store, Runnable::run, duration -> {});

    // when
    final Selection selection;
    try (final var listing = new SegmentListing(reader, LOG_ID, HISTORY, 81, 110, 1_000, true)) {
      selection = listing.select(81, candidate -> CandidateCheck.Accepted.INSTANCE);
    }

    // then
    assertThat(selection).isInstanceOf(Selection.Missing.class);
    final var nextAvailable = ((Selection.Missing) selection).nextAvailable();
    assertThat(nextAvailable).isNotNull();
    assertThat(Objects.requireNonNull(nextAvailable).object().key()).isEqualTo(wider);
  }
}
