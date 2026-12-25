/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ManifestAlreadyExistsException;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Two-stage backups: {@link BackupStore#saveInProgress(Backup)} persists an {@code IN_PROGRESS}
 * manifest, and {@link BackupStore#completeInProgress(Backup)} completes it with a descriptor that
 * is only known once the backup's external references are prepared.
 */
public interface CompletingInProgressBackup {

  UUID FINALIZED_HISTORY_ID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");

  BackupStore getStore();

  Class<? extends Exception> getBackupInInvalidStateExceptionClass();

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void inProgressBackupIsCompletedWithFinalizedDescriptor(final Backup backup) {
    // given
    getStore().saveInProgress(backup).join();
    assertThat(getStore().getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.IN_PROGRESS);

    // when
    getStore().completeInProgress(finalized(backup)).join();

    // then
    final var status = getStore().getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.COMPLETED);
    assertThat(status.descriptor())
        .hasValueSatisfying(
            descriptor -> {
              assertThat(descriptor.snapshotId()).contains("finalized-snapshot-id");
              assertThat(descriptor.firstLogPosition()).hasValue(42L);
              assertThat(descriptor.checkpointPosition())
                  .isEqualTo(backup.descriptor().checkpointPosition());
              assertThat(descriptor.historyId()).contains(FINALIZED_HISTORY_ID);
            });
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void inProgressBackupCannotBeSavedTwice(final Backup backup) {
    // given
    getStore().saveInProgress(backup).join();

    // when / then
    assertThat(getStore().saveInProgress(backup))
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(Throwable.class)
        .withCauseExactlyInstanceOf(ManifestAlreadyExistsException.class);
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void completingMissingBackupIsRejected(final Backup backup) {
    // when / then
    assertThat(getStore().completeInProgress(finalized(backup)))
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(Throwable.class)
        .withCauseExactlyInstanceOf(getBackupInInvalidStateExceptionClass());
    assertThat(getStore().getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.DOES_NOT_EXIST);
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void completingFailedBackupIsRejected(final Backup backup) {
    // given - a new leader marked the backup of its predecessor as failed
    getStore().saveInProgress(backup).join();
    getStore().markFailed(backup.id(), "leader changed").join();

    // when / then - the former leader's completion must not overwrite the failure
    assertThat(getStore().completeInProgress(finalized(backup)))
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(Throwable.class)
        .withCauseExactlyInstanceOf(getBackupInInvalidStateExceptionClass());
    final var status = getStore().getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason()).hasValue("leader changed");
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void completingWithSnapshotFilesIsRejected(final Backup backup) {
    // given
    getStore().saveInProgress(backup).join();
    final var withSnapshotFiles =
        withFiles(backup, Map.of("snapshot-file", Path.of("snapshot-file")), Map.of());

    // when / then - completing only writes the manifest, so it must not publish unuploaded files
    assertThat(getStore().completeInProgress(withSnapshotFiles))
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(Throwable.class)
        .withCauseExactlyInstanceOf(IllegalArgumentException.class);
    assertThat(getStore().getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.IN_PROGRESS);
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void completingWithSegmentFilesIsRejected(final Backup backup) {
    // given
    getStore().saveInProgress(backup).join();
    final var withSegmentFiles =
        withFiles(backup, Map.of(), Map.of("segment-file", Path.of("segment-file")));

    // when / then - completing only writes the manifest, so it must not publish unuploaded files
    assertThat(getStore().completeInProgress(withSegmentFiles))
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(Throwable.class)
        .withCauseExactlyInstanceOf(IllegalArgumentException.class);
    assertThat(getStore().getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.IN_PROGRESS);
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void inProgressBackupIsMarkedFailedIfInProgress(final Backup backup) {
    // given
    getStore().saveInProgress(backup).join();

    // when
    getStore().markFailedIfInProgress(backup.id(), "leader changed").join();

    // then
    final var status = getStore().getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason()).hasValue("leader changed");
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void completedBackupIsNotMarkedFailedIfInProgress(final Backup backup) {
    // given - a former leader completed the backup before a new leader tries to fail it
    getStore().saveInProgress(backup).join();
    getStore().completeInProgress(finalized(backup)).join();

    // when
    getStore().markFailedIfInProgress(backup.id(), "leader changed").join();

    // then
    assertThat(getStore().getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.COMPLETED);
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void failedBackupKeepsItsFailureWhenMarkedFailedIfInProgress(final Backup backup) {
    // given
    getStore().saveInProgress(backup).join();
    getStore().markFailed(backup.id(), "first failure").join();

    // when
    getStore().markFailedIfInProgress(backup.id(), "second failure").join();

    // then
    final var status = getStore().getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.FAILED);
    assertThat(status.failureReason()).hasValue("first failure");
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void deletedBackupIsNotMarkedFailedIfInProgress(final Backup backup) {
    // given
    getStore().save(backup).join();
    getStore().markDeleted(backup.id()).join();

    // when
    getStore().markFailedIfInProgress(backup.id(), "leader changed").join();

    // then
    assertThat(getStore().getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.DELETED);
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  default void missingBackupIsNotCreatedWhenMarkedFailedIfInProgress(final Backup backup) {
    // when
    getStore().markFailedIfInProgress(backup.id(), "leader changed").join();

    // then
    assertThat(getStore().getStatus(backup.id()).join().statusCode())
        .isEqualTo(BackupStatusCode.DOES_NOT_EXIST);
  }

  /** The backup as completed once preparation selected its snapshot and log boundary. */
  static Backup finalized(final Backup backup) {
    final var descriptor = backup.descriptor();
    return new BackupImpl(
        backup.id(),
        new BackupDescriptorImpl(
            Optional.of("finalized-snapshot-id"),
            OptionalLong.of(42L),
            descriptor.checkpointPosition(),
            descriptor.numberOfPartitions(),
            descriptor.brokerVersion(),
            descriptor.checkpointTimestamp(),
            descriptor.checkpointType(),
            Optional.of(FINALIZED_HISTORY_ID),
            Optional.of("finalized-cluster"),
            Optional.of("default")),
        new NamedFileSetImpl(Map.of()),
        new NamedFileSetImpl(Map.of()));
  }

  /** The finalized backup, but carrying the given snapshot and segment files. */
  private static Backup withFiles(
      final Backup backup, final Map<String, Path> snapshot, final Map<String, Path> segments) {
    final var finalized = finalized(backup);
    return new BackupImpl(
        finalized.id(),
        finalized.descriptor(),
        new NamedFileSetImpl(snapshot),
        new NamedFileSetImpl(segments));
  }
}
