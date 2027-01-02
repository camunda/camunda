/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.backup;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride.RDBMS_EXPORTER_NAME;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.assertOnlyInstancesRestored;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.awaitUploadedMarkerAfter;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.createInstances;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.deployProcess;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.latestCheckpointId;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.storedMetadata;
import static io.camunda.zeebe.it.cluster.backup.MarkerRestoreSupport.takeAndAwaitBackup;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.application.commons.rdbms.RdbmsDataSources;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.db.rdbms.sql.ExporterPositionMapper;
import io.camunda.db.rdbms.write.RdbmsMapperBundle;
import io.camunda.management.backups.PartitionBackupInfo;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupConfig;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupStore;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.management.cluster.BrokerState;
import io.camunda.zeebe.management.cluster.PartitionState;
import io.camunda.zeebe.management.cluster.PartitionStateCode;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.actuator.ClusterActuator;
import io.camunda.zeebe.qa.util.actuator.ExportersActuator;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.qa.util.topology.ClusterActuatorAssert;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Restores a time range up to a marker taken after the last backup over the REST API of a broker in
 * {@code RECOVERING} mode, with RDBMS as the secondary storage. The RDBMS exported records past the
 * backup, so only the marker, which the log uploaded after the backup holds, is a restore point the
 * RDBMS is not ahead of.
 */
@ZeebeIntegration
final class InProcessStreamingMarkerRestoreIT {

  private static final int PARTITION_COUNT = 2;

  @TempDir private static Path tempDir;
  private final Path backupDir = tempDir.resolve(UUID.randomUUID().toString());
  private final BackupStore store =
      FilesystemBackupStore.of(
          new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build());

  // DB_CLOSE_DELAY=-1 keeps the in-memory database alive while no connection is open
  private final String h2Url =
      "jdbc:h2:mem:streaming-marker-restore-"
          + UUID.randomUUID()
          + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL";

  @TestZeebe(partitionCount = PARTITION_COUNT)
  private final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withSecondaryStorageType(SecondaryStorageType.rdbms)
          .withUnifiedConfig(
              cfg -> {
                cfg.getCluster().setPartitionCount(PARTITION_COUNT);
                MarkerRestoreSupport.configureBackup(cfg, backupDir);
                cfg.getData()
                    .getPrimaryStorage()
                    .getBackup()
                    .setLogUploadInterval(MarkerRestoreSupport.LOG_UPLOAD_INTERVAL);
                final var secondaryStorage = cfg.getData().getSecondaryStorage();
                secondaryStorage.setType(SecondaryStorageType.rdbms);
                secondaryStorage.setAutoconfigureCamundaExporter(false);
                secondaryStorage.getRdbms().setUrl(h2Url);
                secondaryStorage.getRdbms().setUsername("sa");
                secondaryStorage.getRdbms().setPassword("");
              });

  @AfterEach
  void tearDown() throws SQLException {
    store.closeAsync().join();
    final var dataSources = broker.bean(RdbmsDataSources.class);
    if (dataSources != null) {
      try (final var connection =
              dataSources.dataSourceFor(DEFAULT_PHYSICAL_TENANT_ID).getConnection();
          final var statement = connection.createStatement()) {
        statement.execute("DROP ALL OBJECTS");
      }
    }
  }

  @Test
  void shouldRestoreToAMarkerAfterTheLastBackupInRecoveryMode() {
    // when - the broker is restored up to a marker after the last backup
    final var restore = restoreToAMarkerAfterTheLastBackup();

    // then - new instances on every partition are processed after the restored ones
    assertOnlyInstancesRestored(broker, restore.restored(), restore.discarded());
    MarkerRestoreSupport.assertRestoredJournalsEndedAtMarkerCommand(
        broker, restore.markerEvidence());
  }

  @Test
  @Disabled(
      "Requires history forks (#71721) to continue uploading into the same backup store after an in-place restore")
  void shouldRestoreToAMarkerTakenAfterAnInPlaceRestore() {
    // given - a restore up to a marker after the last backup discarded the instances after it
    final var firstRestore = restoreToAMarkerAfterTheLastBackup();
    final var backupActuator = BackupActuator.of(broker);
    final List<String> createdAfterRestore;
    final CheckpointEntry marker;
    final List<String> createdAfterMarker;
    try (final var client = broker.newClientBuilder().build()) {
      createdAfterRestore = createInstances(client, PARTITION_COUNT);
      marker = awaitUploadedMarkerAfter(store, PARTITION_COUNT, latestCheckpointId(backupActuator));
      createdAfterMarker = createInstances(client, PARTITION_COUNT);
    }

    // when - the broker is restored again, up to the marker it took after the first restore
    restoreInRecoveryMode(firstRestore.from(), marker.checkpointTimestamp());

    // then - the discarded instances stay gone, and those created after the first restore survive
    final List<String> restored = new ArrayList<>(firstRestore.restored());
    restored.addAll(createdAfterRestore);
    final List<String> discarded = new ArrayList<>(firstRestore.discarded());
    discarded.addAll(createdAfterMarker);
    assertOnlyInstancesRestored(broker, restored, discarded);
  }

  /**
   * Creates instances before a backup, between it and a marker after it, and after the marker, then
   * restores the broker in recovery mode up to the marker.
   */
  private MarkerRestore restoreToAMarkerAfterTheLastBackup() {
    final var backupActuator = BackupActuator.of(broker);
    final var exporterPositions = exporterPositionMapper();
    final List<String> createdUntilMarker = new ArrayList<>();
    final Instant from;
    final CheckpointEntry marker;
    final List<String> createdAfterMarker;
    try (final var client = broker.newClientBuilder().build()) {
      deployProcess(client);
      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      final long backupId = takeAndAwaitBackup(backupActuator);
      from = Instant.now();

      createdUntilMarker.addAll(createInstances(client, PARTITION_COUNT));
      awaitExportedPastBackup(exporterPositions, backupActuator, backupId);
      disableRdbmsExporter();
      marker = awaitUploadedMarkerAfter(store, PARTITION_COUNT, latestCheckpointId(backupActuator));
      assertMarkerCoversExportedPositions(exporterPositions, marker.checkpointId());
      createdAfterMarker = createInstances(client, PARTITION_COUNT);
    }
    assertThat(backupActuator.list())
        .describedAs("no backup is taken after the first one")
        .hasSize(1);
    final var markerEvidence =
        MarkerRestoreSupport.awaitAndAssertSegmentMarkerParity(
            broker, store, PARTITION_COUNT, marker.checkpointId());

    restoreInRecoveryMode(from, marker.checkpointTimestamp());
    return new MarkerRestore(from, createdUntilMarker, createdAfterMarker, markerEvidence);
  }

  /** Restores the time range {@code [from, to]} in recovery mode and waits for the partitions. */
  private void restoreInRecoveryMode(final Instant from, final Instant to) {
    final var clusterActuator = ClusterActuator.of(broker);
    try (final var client = broker.newClientBuilder().build()) {
      awaitChangeCompletes(
          clusterActuator, InProcessRestoreTestUtil.changeMode(client, "RECOVERING", false));
      awaitChangeCompletes(
          clusterActuator,
          InProcessRestoreTestUtil.triggerRestore(
              client, Map.<String, Object>of("from", from.toString(), "to", to.toString())));
    }
    await("the broker's partitions are active again")
        .timeout(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(clusterActuator.getTopology().getBrokers())
                    .flatExtracting(BrokerState::getPartitions)
                    .extracting(PartitionState::getState)
                    .allMatch(state -> state == PartitionStateCode.ACTIVE));
  }

  private ExporterPositionMapper exporterPositionMapper() {
    final Map<String, RdbmsMapperBundle> bundles = broker.bean("rdbmsMapperBundles");
    return bundles.get(DEFAULT_PHYSICAL_TENANT_ID).exporterPositionMapper();
  }

  /**
   * Waits until the RDBMS exported records past the backup on every partition, so restoring only
   * the backup would leave the RDBMS ahead of the restored partitions.
   */
  private static void awaitExportedPastBackup(
      final ExporterPositionMapper exporterPositions,
      final BackupActuator backupActuator,
      final long backupId) {
    final Map<Integer, Long> backupPositions =
        backupActuator.status(backupId).getDetails().stream()
            .collect(
                Collectors.toMap(
                    PartitionBackupInfo::getPartitionId,
                    PartitionBackupInfo::getCheckpointPosition));
    await("the RDBMS exported records past backup %d on every partition".formatted(backupId))
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(IntStream.rangeClosed(1, PARTITION_COUNT).boxed())
                    .allSatisfy(
                        partitionId ->
                            assertThat(
                                    exporterPositions.findOne(partitionId).lastExportedPosition())
                                .describedAs("exported position of partition %d", partitionId)
                                .isGreaterThan(backupPositions.get(partitionId))));
  }

  /** Disables the RDBMS exporter and waits until it stopped, so its positions do not move on. */
  private void disableRdbmsExporter() {
    final var response = ExportersActuator.of(broker).disableExporter(RDBMS_EXPORTER_NAME);
    await("the RDBMS exporter is disabled")
        .timeout(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                ClusterActuatorAssert.assertThat(ClusterActuator.of(broker))
                    .hasCompletedChanges(response));
  }

  /** A restore to the marker requires it at or after every partition's exported position. */
  private void assertMarkerCoversExportedPositions(
      final ExporterPositionMapper exporterPositions, final long markerId) {
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      final var markerPosition =
          storedMetadata(store, partitionId).checkpoints().stream()
              .filter(checkpoint -> checkpoint.checkpointId() == markerId)
              .findFirst()
              .orElseThrow()
              .checkpointPosition();
      assertThat(markerPosition)
          .describedAs("position of marker %d on partition %d", markerId, partitionId)
          .isGreaterThanOrEqualTo(exporterPositions.findOne(partitionId).lastExportedPosition());
    }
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
   * A restore up to a marker after the last backup: the time range it restored from, and the
   * instances created up to the marker it keeps and after the marker it discards.
   */
  private record MarkerRestore(
      Instant from,
      List<String> restored,
      List<String> discarded,
      Map<Integer, BackupSegmentEntry> markerEvidence) {}
}
