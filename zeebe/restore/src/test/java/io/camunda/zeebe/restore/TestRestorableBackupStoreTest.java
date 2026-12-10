/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.ManifestAlreadyExistsException;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The restore tests run real backup services against {@link TestRestorableBackupStore}, so it has
 * to report manifests as a real store does.
 */
final class TestRestorableBackupStoreTest {

  private static final BackupIdentifierImpl ID = new BackupIdentifierImpl(1, 1, 5);
  private static final BackupIdentifierWildcardImpl PARTITION_1 =
      new BackupIdentifierWildcardImpl(Optional.empty(), Optional.of(1), CheckpointPattern.any());

  private final TestRestorableBackupStore store = new TestRestorableBackupStore();

  @Test
  void shouldReportAnInProgressManifest() {
    // when
    store.saveInProgress(backup()).join();

    // then
    assertThat(store.getStatus(ID).join().statusCode()).isEqualTo(BackupStatusCode.IN_PROGRESS);
    assertThat(store.list(PARTITION_1).join())
        .extracting(BackupStatus::id, BackupStatus::statusCode)
        .containsExactly(tuple(ID, BackupStatusCode.IN_PROGRESS));
  }

  @Test
  void shouldReportAnInProgressManifestMarkedFailedAsFailed() {
    // given
    store.saveInProgress(backup()).join();

    // when
    store.markFailed(ID, "lost leadership").join();

    // then
    final var status = store.getStatus(ID).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason()).hasValue("lost leadership");
    assertThat(status.descriptor()).isPresent();
    assertThat(store.list(PARTITION_1).join())
        .extracting(BackupStatus::statusCode)
        .containsExactly(BackupStatusCode.FAILED);
  }

  @Test
  void shouldRejectAnInProgressManifestForABackupThatHasOne() {
    // given
    store.saveInProgress(backup()).join();

    // when
    final var second = store.saveInProgress(backup());

    // then
    assertThat(second)
        .failsWithin(Duration.ZERO)
        .withThrowableThat()
        .withCauseInstanceOf(ManifestAlreadyExistsException.class);
  }

  @Test
  void shouldRejectAnInProgressManifestForAFailedBackup() {
    // given
    store.saveInProgress(backup()).join();
    store.markFailed(ID, "lost leadership").join();

    // when
    final var retried = store.saveInProgress(backup());

    // then
    assertThat(retried)
        .failsWithin(Duration.ZERO)
        .withThrowableThat()
        .withCauseInstanceOf(ManifestAlreadyExistsException.class);
  }

  private static BackupImpl backup() {
    return new BackupImpl(
        ID,
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(1),
            100,
            1,
            "8.11.0",
            Instant.EPOCH,
            CheckpointType.MANUAL_BACKUP),
        new NamedFileSetImpl(Map.of()),
        new NamedFileSetImpl(Map.of()));
  }
}
