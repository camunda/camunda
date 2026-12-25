/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.transport.backupapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.processing.state.CheckpointState;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import org.junit.jupiter.api.Test;

final class CheckpointSnapshotReserverTest {

  @Test
  void shouldSkipForceSnapshotAndReservationWhenStreamingLayoutIsEnabled() {
    // given
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    final var snapshotTrigger = mock(SnapshotTrigger.class);
    final var checkpointState = mock(CheckpointState.class);
    when(checkpointState.getLatestCheckpointId()).thenReturn(0L);
    final var reserver =
        new CheckpointSnapshotReserver(
            snapshotStore,
            snapshotTrigger,
            checkpointState,
            new TestConcurrencyControl(),
            BackupFormatGate.alwaysNewLayout());

    // when
    final var reserved = reserver.reserveFor(1L, CheckpointType.MANUAL_BACKUP).join();

    // then
    assertThat(reserved).isEmpty();
    verifyNoInteractions(snapshotTrigger, snapshotStore);
  }
}
