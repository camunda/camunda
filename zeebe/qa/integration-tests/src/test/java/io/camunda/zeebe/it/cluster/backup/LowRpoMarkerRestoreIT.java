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
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.createInstances;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.deployProcess;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.latestCheckpointId;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.takeAndAwaitBackup;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupConfig;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupStore;
import io.camunda.zeebe.management.cluster.BrokerState;
import io.camunda.zeebe.management.cluster.PartitionState;
import io.camunda.zeebe.management.cluster.PartitionStateCode;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.actuator.ClusterActuator;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.qa.util.topology.ClusterActuatorAssert;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Restores a time range up to a marker checkpoint taken after the last backup, with no backup after
 * it: the restore continues the backup's log with the log the broker uploaded continuously. Both
 * the standalone restore app and a broker in recovery mode find that log from the backup store
 * alone, without being told the cluster id.
 */
@ZeebeIntegration
final class LowRpoMarkerRestoreIT {

  private static final int PARTITION_COUNT = 2;

  @TempDir private static Path tempDir;
  private final Path backupDir = tempDir.resolve(UUID.randomUUID().toString());
  private final BackupStore store =
      FilesystemBackupStore.of(
          new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build());

  @TestZeebe(partitionCount = PARTITION_COUNT)
  private final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withSecondaryStorageType(SecondaryStorageType.none)
          .withUnifiedConfig(
              cfg -> {
                cfg.getCluster().setPartitionCount(PARTITION_COUNT);
                MarkerRestoreSupport.configureBackup(cfg, backupDir);
                cfg.getData()
                    .getPrimaryStorage()
                    .getBackup()
                    .setLogUploadInterval(MarkerRestoreSupport.LOG_UPLOAD_INTERVAL);
              });

  @AfterEach
  void tearDown() {
    store.closeAsync().join();
  }

  @Test
  void shouldRestoreToAMarkerAfterTheLastBackupWithTheRestoreApp() throws Exception {
    // given
    final var history = takeBackupAndMarkerAfterIt();

    // when
    MarkerRestoreSupport.restoreWithRestoreApp(
        broker, backupDir, PARTITION_COUNT, history.from(), history.marker().checkpointTimestamp());

    // then
    assertOnlyInstancesRestored(broker, history.createdUntilMarker(), history.createdAfterMarker());
  }

  @Test
  void shouldRestoreToAMarkerAfterTheLastBackupInRecoveryMode() {
    // given
    final var history = takeBackupAndMarkerAfterIt();

    // when
    final var clusterActuator = ClusterActuator.of(broker);
    try (final var client = broker.newClientBuilder().build()) {
      awaitChangeCompletes(
          clusterActuator, InProcessRestoreTestUtil.changeMode(client, "RECOVERING", false));
      awaitChangeCompletes(
          clusterActuator,
          InProcessRestoreTestUtil.triggerRestore(
              client,
              Map.<String, Object>of(
                  "from",
                  history.from().toString(),
                  "to",
                  history.marker().checkpointTimestamp().toString())));
    }
    await("the broker's partitions are active again")
        .timeout(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(clusterActuator.getTopology().getBrokers())
                    .flatExtracting(BrokerState::getPartitions)
                    .extracting(PartitionState::getState)
                    .allMatch(state -> state == PartitionStateCode.ACTIVE));

    // then
    assertOnlyInstancesRestored(broker, history.createdUntilMarker(), history.createdAfterMarker());
  }

  /**
   * Takes one backup and waits for a marker after it that is published and uploaded, with instances
   * created before the backup, between the backup and the marker, and after the marker.
   */
  private History takeBackupAndMarkerAfterIt() {
    final var backupActuator = BackupActuator.of(broker);
    final List<String> createdUntilMarker = new ArrayList<>();
    final Instant from;
    final CheckpointEntry marker;
    final List<String> createdAfterMarker;
    try (final var client = broker.newClientBuilder().build()) {
      deployProcess(client);
      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      takeAndAwaitBackup(backupActuator);
      from = Instant.now();

      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      marker = awaitUploadedMarkerAfter(store, PARTITION_COUNT, latestCheckpointId(backupActuator));
      createdAfterMarker = createInstances(client, PARTITION_COUNT);
    }
    assertThat(backupActuator.list())
        .describedAs("no backup is taken after the first one")
        .hasSize(1);
    return new History(from, marker, createdUntilMarker, createdAfterMarker);
  }

  private static void awaitChangeCompletes(
      final ClusterActuator clusterActuator, final long changeId) {
    await("cluster change %d completes".formatted(changeId))
        .timeout(Duration.ofSeconds(90))
        .pollInterval(Duration.ofSeconds(1))
        .untilAsserted(
            () ->
                ClusterActuatorAssert.assertThat(clusterActuator)
                    .hasCompletedChanges(changeId)
                    .doesNotHavePendingChanges());
  }

  /**
   * @param from a time after the backup, before the marker
   * @param marker the marker after the backup, as partition 1 took it
   * @param createdUntilMarker the tags of the instances created before the marker
   * @param createdAfterMarker the tags of the instances created after the marker
   */
  private record History(
      Instant from,
      CheckpointEntry marker,
      List<String> createdUntilMarker,
      List<String> createdAfterMarker) {}
}
