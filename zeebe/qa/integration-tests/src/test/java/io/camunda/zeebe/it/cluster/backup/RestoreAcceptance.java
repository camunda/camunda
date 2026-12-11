/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.backup;

import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.assertOnlyInstancesRestored;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.awaitUploadedMarkerAfter;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.checkpointTimestamp;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.createInstances;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.deployProcess;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.latestCheckpointId;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.restoreWithRestoreApp;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.storedMetadata;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.takeAndAwaitBackup;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatNoException;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.management.backups.BackupInfo;
import io.camunda.management.backups.StateCode;
import io.camunda.management.backups.TakeBackupRuntimeResponse;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.actuator.PartitionsActuator;
import io.camunda.zeebe.qa.util.cluster.TestRestoreApp;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.NoSuchElementException;
import java.util.Objects;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public interface RestoreAcceptance {
  @Test
  default void shouldRunRestore() {
    // given
    final var backupId = 17;

    // when
    takeBackup(backupId);

    // then
    assertThatNoException().isThrownBy(() -> restoreBackup(backupId));
  }

  @Test
  default void shouldFailForNonExistingBackup() {
    // then -- restore application exits with an error code
    assertThatCode(() -> restoreBackup(1234))
        .hasMessageContaining("No completed backup found with backup id 1234")
        .isInstanceOf(NoSuchElementException.class);
  }

  /**
   * Restores a backup of a broker uploading its log continuously: the backup only refers to the
   * uploaded log and an archived snapshot, and the restore brings back the state up to it.
   */
  @Test
  default void shouldRestoreStreamingBackupById(@TempDir final Path workingDirectory)
      throws Exception {
    final var store = createBackupStore();
    try (final var broker = startStreamingBroker(workingDirectory);
        final var client = broker.newClientBuilder().build()) {
      // given - a streaming backup does not force a snapshot, so one is archived before it
      final var backupActuator = BackupActuator.of(broker);
      deployProcess(client);
      final var createdBeforeBackup = new ArrayList<>(createInstances(client, 1));
      takeAndAwaitBackup(backupActuator);
      awaitArchivedSnapshot(broker, store);
      createdBeforeBackup.addAll(createInstances(client, 1));
      final long backupId = takeAndAwaitBackup(backupActuator);
      final var createdAfterBackup = createInstances(client, 1);
      assertStreamingBackup(store, backupId, workingDirectory.resolve("downloaded-backup"));
      assertThat(backupDescriptor(store, backupId).snapshotId())
          .describedAs("the backup restores from an archived snapshot")
          .isPresent();

      // when
      restoreWithRestoreApp(
          broker, 1, this::configureStreamingBackups, app -> app.withBackupId(backupId));

      // then
      assertOnlyInstancesRestored(broker, createdBeforeBackup, createdAfterBackup);
    } finally {
      store.closeAsync().join();
    }
  }

  /**
   * Restores a time range up to a marker taken after the last backup of a broker uploading its log
   * continuously, which only the uploaded log holds.
   */
  @Test
  default void shouldRestoreStreamingBackupByTimeRangeUpToAMarker(
      @TempDir final Path workingDirectory) throws Exception {
    final var store = createBackupStore();
    try (final var broker = startStreamingBroker(workingDirectory);
        final var client = broker.newClientBuilder().build()) {
      // given
      final var backupActuator = BackupActuator.of(broker);
      deployProcess(client);
      final var createdUntilMarker = new ArrayList<>(createInstances(client, 1));
      final long backupId = takeAndAwaitBackup(backupActuator);
      assertStreamingBackup(store, backupId, workingDirectory.resolve("downloaded-backup"));
      createdUntilMarker.addAll(createInstances(client, 1));
      final var marker = awaitUploadedMarkerAfter(store, 1, latestCheckpointId(backupActuator));
      final var createdAfterMarker = createInstances(client, 1);
      // the store may hold other tests' backups, so only this broker's checkpoints count
      assertThat(latestBackupCheckpointId(store))
          .describedAs("no backup after backup %d", backupId)
          .isEqualTo(backupId);

      // when
      restoreWithRestoreApp(
          broker,
          1,
          this::configureStreamingBackups,
          app ->
              app.withTimeRange(
                  checkpointTimestamp(store, backupId), marker.checkpointTimestamp()));

      // then
      assertOnlyInstancesRestored(broker, createdUntilMarker, createdAfterMarker);
    } finally {
      store.closeAsync().join();
    }
  }

  private TestStandaloneBroker startStreamingBroker(final Path workingDirectory) {
    return new TestStandaloneBroker()
        .withSecondaryStorageType(SecondaryStorageType.none)
        .withUnifiedConfig(this::configureStreamingBackups)
        .withWorkingDirectory(workingDirectory)
        .start()
        .awaitCompleteTopology();
  }

  /** Continuous backups taking a marker every few seconds, uploading the log in between. */
  private void configureStreamingBackups(final Camunda cfg) {
    configureBackupStore(cfg);
    cfg.getCluster().setPartitionCount(1);
    final var backup = cfg.getData().getPrimaryStorage().getBackup();
    backup.setContinuous(true);
    backup.setCheckpointInterval(MarkerRestoreSupport.CHECKPOINT_INTERVAL);
    backup.setLogUploadInterval(MarkerRestoreSupport.LOG_UPLOAD_INTERVAL);
  }

  /**
   * Asserts that the backup is in the streaming layout: its manifest names the uploaded log and
   * holds no files of its own.
   */
  private static void assertStreamingBackup(
      final BackupStore store, final long backupId, final Path downloadDirectory) throws Exception {
    assertThat(backupDescriptor(store, backupId).historyId()).isPresent();
    final var downloaded =
        store
            .restore(
                new BackupIdentifierImpl(0, 1, backupId),
                Files.createDirectories(downloadDirectory))
            .join();
    assertThat(downloaded.snapshot().names()).isEmpty();
    assertThat(downloaded.segments().names()).isEmpty();
  }

  private static BackupDescriptor backupDescriptor(final BackupStore store, final long backupId) {
    return store
        .getStatus(new BackupIdentifierImpl(0, 1, backupId))
        .join()
        .descriptor()
        .orElseThrow();
  }

  /** The id of the latest backup checkpoint partition 1 published to its backup metadata. */
  private static long latestBackupCheckpointId(final BackupStore store) {
    return storedMetadata(store, 1).checkpoints().stream()
        .filter(checkpoint -> checkpoint.checkpointType().shouldCreateBackup())
        .mapToLong(CheckpointEntry::checkpointId)
        .max()
        .orElseThrow();
  }

  /** Takes a snapshot on partition 1 and waits until the broker has archived it in the store. */
  private static void awaitArchivedSnapshot(
      final TestStandaloneBroker broker, final BackupStore store) {
    final var partitions = PartitionsActuator.of(broker);
    partitions.takeSnapshot();
    final String snapshotId =
        Awaitility.await("a snapshot is taken")
            .atMost(Duration.ofSeconds(60))
            .until(() -> partitions.query().get(1).snapshotId(), Objects::nonNull);
    final var metadata = storedMetadata(store, 1);
    final var logId =
        new LogId(metadata.clusterId().orElseThrow(), metadata.tenantId().orElseThrow(), 1);
    final var archive = new SnapshotArchive(store.objectStore());
    Awaitility.await("snapshot %s is archived".formatted(snapshotId))
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .until(() -> archive.getManifest(logId, snapshotId).isPresent());
  }

  private void takeBackup(final long backupId) {
    try (final var zeebe =
        new TestStandaloneBroker()
            .withUnifiedConfig(this::configureBackupStore)
            .start()
            .awaitCompleteTopology()) {
      final var actuator = BackupActuator.of(zeebe);

      try (final var client = zeebe.newClientBuilder().build()) {
        client.newPublishMessageCommand().messageName("name").correlationKey("key").send().join();
      }

      final PartitionsActuator partitions = PartitionsActuator.of(zeebe);
      partitions.takeSnapshot();

      Awaitility.await("Snapshot is taken")
          .atMost(Duration.ofSeconds(60))
          .until(() -> partitions.query().get(1).snapshotId(), Objects::nonNull);

      assertThat(actuator.take(backupId)).isInstanceOf(TakeBackupRuntimeResponse.class);
      Awaitility.await("until a backup exists with the given ID")
          .atMost(Duration.ofSeconds(60))
          .ignoreExceptions() // 404 NOT_FOUND throws exception
          .untilAsserted(
              () -> {
                final var status = actuator.status(backupId);
                assertThat(status)
                    .extracting(BackupInfo::getBackupId, BackupInfo::getState)
                    .containsExactly(backupId, StateCode.COMPLETED);
              });
    }
  }

  private void restoreBackup(final long backupId) {
    final var restore =
        new TestRestoreApp()
            .withUnifiedConfig(this::configureBackupStore)
            .withBackupId(backupId)
            .start();
    restore.close();
  }

  /** RestoreApp can only be configured via UnifiedConfiguration */
  void configureBackupStore(final Camunda cfg);

  /** A client of the backup store {@link #configureBackupStore(Camunda)} configures. */
  BackupStore createBackupStore();
}
