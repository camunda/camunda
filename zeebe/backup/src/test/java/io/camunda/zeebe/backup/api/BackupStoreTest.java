/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import org.junit.jupiter.api.Test;

final class BackupStoreTest {

  private final BackupStore store = mock(BackupStore.class, CALLS_REAL_METHODS);
  private final Backup backup = mock(Backup.class);

  @Test
  void shouldFailInProgressSaveUnlessImplemented() {
    // when
    final var saved = store.saveInProgress(backup);

    // then
    assertThat(saved)
        .failsWithin(Duration.ZERO)
        .withThrowableThat()
        .withCauseInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void shouldFailInProgressCompletionUnlessImplementedInsteadOfSaving() {
    // when
    final var completed = store.completeInProgress(backup);

    // then - the completion is not downgraded to an unfenced save
    assertThat(completed)
        .failsWithin(Duration.ZERO)
        .withThrowableThat()
        .withCauseInstanceOf(UnsupportedOperationException.class);
    verify(store, never()).save(backup);
  }
}
