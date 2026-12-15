/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup.BackupStoreType;
import io.camunda.management.backups.CheckpointType;
import io.camunda.management.backups.PartitionCheckpointState;
import io.camunda.management.backups.StateCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupConfig;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupStore;
import io.camunda.zeebe.backup.management.BackupMetadataSyncer;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies with real brokers that each partition's backup metadata file follows its state: marker
 * checkpoints are published when logs are uploaded continuously, failed writes are retried until
 * they succeed, and a new leader leaves the file alone on startup until a backup, marker, or manual
 * sync writes its recovered state, including what its predecessor failed to write.
 */
@ZeebeIntegration
final class BackupMetadataSyncDurabilityIT {

  private static final int PARTITION_ID = 1;
  private static final String BEHIND_METRIC = "zeebe.backup.metadata.sync.behind";
  private static final Pattern BACKUP_ID = Pattern.compile("backup with id (\\d+)");

  @TempDir private static Path tempDir;
  private final Path backupDir = tempDir.resolve(UUID.randomUUID().toString());
  private final BackupStore fsStore =
      FilesystemBackupStore.of(
          new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build());

  @TestZeebe(autoStart = false)
  private final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withSecondaryStorageType(SecondaryStorageType.none)
          .withUnifiedConfig(
              cfg -> {
                final var backup = cfg.getData().getPrimaryStorage().getBackup();
                backup.setStore(BackupStoreType.FILESYSTEM);
                backup.getFilesystem().setBasePath(backupDir.toString());
                backup.setContinuous(true);
                backup.setLogUploadInterval(Duration.ofMillis(200));
                backup.setCheckpointInterval(Duration.ofSeconds(3));
              });

  @TestZeebe(autoStart = false)
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(3)
          .withPartitionsCount(1)
          .withReplicationFactor(3)
          .withEmbeddedGateway(true)
          .withBrokerConfig(
              node ->
                  node.withSecondaryStorageType(SecondaryStorageType.none)
                      .withUnifiedConfig(
                          cfg -> {
                            final var backup = cfg.getData().getPrimaryStorage().getBackup();
                            backup.setStore(BackupStoreType.FILESYSTEM);
                            backup.getFilesystem().setBasePath(backupDir.toString());
                            backup.setContinuous(true);
                          }))
          .build();

  @AfterEach
  void tearDown() {
    fsStore.closeAsync().join();
  }

  @Test
  void shouldPublishMarkerCheckpointsToTheBackupMetadata() {
    // given
    broker.start().awaitCompleteTopology();
    final var actuator = BackupActuator.of(broker);
    final long firstMarker = awaitMarkerAfter(actuator, -1L);

    // when - the scheduler takes another marker
    final long nextMarker = awaitMarkerAfter(actuator, firstMarker);

    // then - without any backup, only creating the marker can have written it
    await("marker %d is in the backup metadata".formatted(nextMarker))
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(storedMetadata().checkpoints())
                    .filteredOn(checkpoint -> checkpoint.checkpointId() == nextMarker)
                    .singleElement()
                    .returns(
                        io.camunda.zeebe.protocol.record.value.management.CheckpointType.MARKER,
                        CheckpointEntry::checkpointType));
    assertThat(actuator.list()).isEmpty();
  }

  @Test
  void shouldCatchUpTheBackupMetadataAfterAnOutageAndALeaderChange() throws IOException {
    // given - the leader only records its state on startup, so the operator syncs it once
    cluster.start().awaitCompleteTopology();
    final var actuator = BackupActuator.of(cluster.availableGateway());
    await("a manual sync writes the backup metadata")
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .until(
            () -> {
              actuator.syncMetadata();
              return fsStore.loadBackupMetadata(PARTITION_ID).join().isPresent();
            });

    // when - writing the metadata fails while a backup is confirmed
    final long firstBackup;
    try (final var outage = MetadataOutage.start(metadataDirectory())) {
      firstBackup = takeBackup(actuator);
      await("the leader reports its metadata as behind")
          .atMost(Duration.ofSeconds(30))
          .ignoreExceptions()
          .untilAsserted(() -> assertThat(behind(cluster.leaderForPartition(1))).isOne());
      assertThat(storedCheckpointIds(outage.displacedMetadata())).doesNotContain(firstBackup);
    }

    // then - the leader retries until the write succeeds
    await("the leader catches up once the store recovers")
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              assertThat(storedCheckpointIds()).contains(firstBackup);
              assertThat(behind(cluster.leaderForPartition(1))).isZero();
            });

    // when - the leader fails to write the next backup and is stopped before the store recovers
    final var oldLeader = cluster.leaderForPartition(1);
    final long secondBackup;
    try (final var ignored = MetadataOutage.start(metadataDirectory())) {
      secondBackup = takeBackup(actuator);
      await("the old leader reports its metadata as behind")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() -> assertThat(behind(oldLeader)).isOne());
      oldLeader.stop();
    }
    await("a new leader is elected")
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .until(() -> cluster.leaderForPartition(1).nodeId() != oldLeader.nodeId());

    // then - the new leader does not overwrite the stored metadata on startup
    await("the new leader leaves the stored metadata alone")
        .during(Duration.ofSeconds(5))
        .atMost(Duration.ofSeconds(10))
        .untilAsserted(() -> assertThat(storedCheckpointIds()).doesNotContain(secondBackup));

    // when - the operator syncs the metadata through a gateway that is still running
    await("a manual sync on the new leader succeeds")
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(() -> BackupActuator.of(cluster.availableGateway()).syncMetadata());

    // then - the new leader writes its full recovered state, which its predecessor failed to write
    assertThat(storedCheckpointIds()).contains(firstBackup, secondBackup);
    assertThat(behind(cluster.leaderForPartition(1))).isZero();
  }

  private long awaitMarkerAfter(final BackupActuator actuator, final long previousMarker) {
    return await("a marker checkpoint after %d".formatted(previousMarker))
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .until(
            () ->
                actuator.state().getCheckpointStates().stream()
                    .filter(state -> state.getCheckpointType() == CheckpointType.MARKER)
                    .mapToLong(PartitionCheckpointState::getCheckpointId)
                    .max()
                    .orElse(-1L),
            marker -> marker > previousMarker);
  }

  private static long takeBackup(final BackupActuator actuator) {
    final var matcher = BACKUP_ID.matcher(actuator.take().getMessage());
    assertThat(matcher.find()).isTrue();
    final long backupId = Long.parseLong(matcher.group(1));
    await("backup %d completes".formatted(backupId))
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () -> assertThat(actuator.status(backupId).getState()).isEqualTo(StateCode.COMPLETED));
    return backupId;
  }

  private BackupMetadata storedMetadata() throws IOException {
    return BackupMetadataSyncer.MAPPER.readValue(
        fsStore.loadBackupMetadata(PARTITION_ID).join().orElseThrow(), BackupMetadata.class);
  }

  private List<Long> storedCheckpointIds() throws IOException {
    return storedMetadata().checkpoints().stream().map(CheckpointEntry::checkpointId).toList();
  }

  private static List<Long> storedCheckpointIds(final Path metadataFile) throws IOException {
    return BackupMetadataSyncer.MAPPER
        .readValue(metadataFile.toFile(), BackupMetadata.class)
        .checkpoints()
        .stream()
        .map(CheckpointEntry::checkpointId)
        .toList();
  }

  private Path metadataDirectory() {
    return backupDir.resolve("metadata").resolve(String.valueOf(PARTITION_ID));
  }

  private static double behind(final TestStandaloneBroker broker) {
    final var gauge = broker.bean(MeterRegistry.class).find(BEHIND_METRIC).gauge();
    return gauge == null ? 0.0 : gauge.value();
  }

  /**
   * Makes metadata writes fail regardless of file permissions or the user running the test, by
   * putting a regular file where the partition's metadata directory is expected.
   */
  private record MetadataOutage(Path directory, Path displaced) implements AutoCloseable {

    static MetadataOutage start(final Path directory) throws IOException {
      final var displaced = directory.resolveSibling(directory.getFileName() + ".outage");
      Files.move(directory, displaced, StandardCopyOption.ATOMIC_MOVE);
      Files.createFile(directory);
      return new MetadataOutage(directory, displaced);
    }

    Path displacedMetadata() {
      return displaced.resolve("metadata.json");
    }

    @Override
    public void close() throws IOException {
      Files.delete(directory);
      Files.move(displaced, directory, StandardCopyOption.ATOMIC_MOVE);
    }
  }
}
