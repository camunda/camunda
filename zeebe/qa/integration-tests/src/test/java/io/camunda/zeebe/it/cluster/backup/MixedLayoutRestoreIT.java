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
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.takeAndAwaitBackup;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupConfig;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupStore;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Restores a time range across the switch from backups in the legacy layout to continuously
 * uploaded logs, which happens when a broker restarts with a log upload interval: the legacy
 * backups are restored from their own files, and everything after them from the uploaded log.
 */
@ZeebeIntegration
final class MixedLayoutRestoreIT {

  private static final int PARTITION_COUNT = 1;

  @TempDir private static Path tempDir;
  private final Path backupDir = tempDir.resolve(UUID.randomUUID().toString());
  private final BackupStore store =
      FilesystemBackupStore.of(
          new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build());

  /** Starts without a log upload interval, so it takes backups in the legacy layout. */
  @TestZeebe(partitionCount = PARTITION_COUNT)
  private final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withSecondaryStorageType(SecondaryStorageType.none)
          .withUnifiedConfig(
              cfg -> {
                cfg.getCluster().setPartitionCount(PARTITION_COUNT);
                MarkerRestoreSupport.configureBackup(cfg, backupDir);
              });

  private BackupActuator backupActuator;

  @AfterEach
  void tearDown() {
    store.closeAsync().join();
  }

  @Test
  void shouldRestoreAcrossLegacyAndStreamingBackupsUpToAMarker() throws Exception {
    // given - two legacy backups, then a streaming backup and a marker after the switch
    final List<String> createdUntilMarker = new ArrayList<>();
    final long firstBackup;
    try (final var client = broker.newClientBuilder().build()) {
      backupActuator = BackupActuator.of(broker);
      deployProcess(client);
      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      firstBackup = takeAndAwaitBackup(backupActuator);
      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      takeAndAwaitBackup(backupActuator);
    }

    restartUploadingLogs();
    final long streamingBackup;
    final long marker;
    final List<String> createdAfterMarker;
    try (final var client = broker.newClientBuilder().build()) {
      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      streamingBackup = takeAndAwaitBackup(backupActuator);
      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      marker =
          awaitUploadedMarkerAfter(store, PARTITION_COUNT, latestCheckpointId(backupActuator))
              .checkpointId();
      createdAfterMarker = createInstances(client, PARTITION_COUNT);
    }
    assertThat(isStreamingBackup(firstBackup)).describedAs("first backup is legacy").isFalse();
    assertThat(isStreamingBackup(streamingBackup)).describedAs("last backup streams").isTrue();

    // when - the time range starts at the first backup, so every backup is restored
    restoreWithRestoreApp(
        broker,
        backupDir,
        PARTITION_COUNT,
        checkpointTimestamp(store, firstBackup),
        checkpointTimestamp(store, marker));

    // then
    assertOnlyInstancesRestored(broker, createdUntilMarker, createdAfterMarker);
  }

  @Test
  void shouldRestoreAMarkerAfterTheLastLegacyBackupFromTheLogUploadedAfterIt() throws Exception {
    // given - a legacy backup, then a marker after the switch, without any backup after it
    final List<String> createdUntilMarker = new ArrayList<>();
    final long legacyBackup;
    try (final var client = broker.newClientBuilder().build()) {
      backupActuator = BackupActuator.of(broker);
      deployProcess(client);
      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      legacyBackup = takeAndAwaitBackup(backupActuator);
    }

    restartUploadingLogs();
    final long marker;
    final List<String> createdAfterMarker;
    try (final var client = broker.newClientBuilder().build()) {
      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      marker =
          awaitUploadedMarkerAfter(store, PARTITION_COUNT, latestCheckpointId(backupActuator))
              .checkpointId();
      createdAfterMarker = createInstances(client, PARTITION_COUNT);
    }
    assertThat(isStreamingBackup(legacyBackup)).describedAs("the backup is legacy").isFalse();
    assertThat(backupActuator.list()).describedAs("no backup after the switch").hasSize(1);

    // when
    restoreWithRestoreApp(
        broker,
        backupDir,
        PARTITION_COUNT,
        checkpointTimestamp(store, legacyBackup),
        checkpointTimestamp(store, marker));

    // then
    assertOnlyInstancesRestored(broker, createdUntilMarker, createdAfterMarker);
  }

  private void restartUploadingLogs() {
    broker.stop();
    broker
        .unifiedConfig()
        .getData()
        .getPrimaryStorage()
        .getBackup()
        .setLogUploadInterval(MarkerRestoreSupport.LOG_UPLOAD_INTERVAL);
    broker.start().awaitCompleteTopology(broker.unifiedConfig());
    backupActuator = BackupActuator.of(broker);
  }

  private boolean isStreamingBackup(final long backupId) {
    return store
        .getStatus(new BackupIdentifierImpl(0, 1, backupId))
        .join()
        .descriptor()
        .orElseThrow()
        .historyId()
        .isPresent();
  }
}
