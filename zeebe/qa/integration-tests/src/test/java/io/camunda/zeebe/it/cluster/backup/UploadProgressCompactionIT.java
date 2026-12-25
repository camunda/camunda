/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.backup;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.client.CamundaClient;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup.BackupStoreType;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupConfig;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupStore;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.actuator.PartitionsActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@ZeebeIntegration
final class UploadProgressCompactionIT {

  private static final Duration LOG_UPLOAD_INTERVAL = Duration.ofSeconds(1);
  private static final String CLUSTER_ID = "upload-progress-it";

  @TempDir private static Path backupDir;

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(3)
          .withPartitionsCount(1)
          .withReplicationFactor(3)
          .withEmbeddedGateway(true)
          .withBrokerConfig(this::configureBroker)
          .build();

  @BeforeAll
  static void blockStreamingLogUploads() throws IOException {
    // Pre-create FilesystemBackupStore's subdirectories so broker startup succeeds, then place a
    // regular blocker file at the cluster's object-store prefix so LogUploadService cannot advance
    // UploadProgress in the background (root-safe alternative to chmod).
    final var store =
        FilesystemBackupStore.of(
            new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build());
    // objectStore() is lazy; touching it creates the streaming/ and staging directories
    store.objectStore();
    store.closeAsync().join();
    Files.createFile(backupDir.resolve(BackupStore.STREAMING_DIRECTORY_NAME).resolve(CLUSTER_ID));
  }

  private void configureBroker(final TestStandaloneBroker broker) {
    broker
        .withSecondaryStorageType(SecondaryStorageType.none)
        .withUnifiedConfig(
            cfg -> {
              cfg.getCluster().setClusterId(CLUSTER_ID);
              final var backup = cfg.getData().getPrimaryStorage().getBackup();
              backup.setStore(BackupStoreType.FILESYSTEM);
              backup.getFilesystem().setBasePath(backupDir.toString());
              backup.setContinuous(true);
              backup.setLogUploadInterval(LOG_UPLOAD_INTERVAL);
              cfg.getData().getExport().setDistributionInterval(Duration.ofMillis(200));
            });
  }

  @Test
  void shouldReplicatePersistAndCapCompactionByUploadProgressAcrossReplicasAndRestarts()
      throws IOException {
    // given - process data on a 3-broker RF=3 cluster with log-upload-interval enabled
    try (final CamundaClient client = cluster.newClientBuilder().build()) {
      client
          .newDeployResourceCommand()
          .addProcessModel(
              Bpmn.createExecutableProcess("process").startEvent().endEvent().done(),
              "process.bpmn")
          .send()
          .join();
      for (int i = 0; i < 5; i++) {
        client.newCreateInstanceCommand().bpmnProcessId("process").latestVersion().send().join();
      }
    }

    // Wait for all brokers to have processed and exported records so only UploadProgress pins
    // compaction at index 0.
    await("all replicas process and export records")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              for (final var broker : cluster.brokers().values()) {
                assertThat(processedPosition(broker)).isGreaterThan(1L);
                assertThat(exportedPosition(broker)).isGreaterThan(1L);
              }
            });

    // Without UploadProgress or any confirmed backup, snapshots must stay pinned at index 0
    triggerSnapshotsOnAllBrokers();
    await("snapshots remain pinned at index 0 while UploadProgress is absent")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              for (final var broker : cluster.brokers().values()) {
                assertThat(snapshotIndex(broker)).isEqualTo(0L);
              }
            });

    // when - leader records and broadcasts UploadProgress matching the real index/position of
    // currently processed records
    final var leaderBroker = cluster.leaderForPartition(1);
    final var leaderPartition = partitionOne(leaderBroker);
    final long targetPosition = processedPosition(leaderBroker);
    final long uploadedIndex;
    try (final var reader = raftPartitionOne(leaderBroker).getServer().openReader()) {
      uploadedIndex = reader.seekToAsqn(targetPosition);
    }
    assertThat(uploadedIndex).isGreaterThan(0L);
    // Progress of the active history, so neither the leader's uploader nor any replica's compaction
    // bound drops it as another history's.
    final var activeHistoryId =
        DeterministicHistorySupplier.historyId(CLUSTER_ID, DEFAULT_PHYSICAL_TENANT_ID).toString();
    final var uploaded = UploadedPosition.of(activeHistoryId, uploadedIndex, targetPosition, true);
    assertThat(leaderPartition.getUploadProgress().advance(uploaded)).isTrue();
    leaderPartition.getUploadProgressBroadcaster().join().broadcastCurrent();

    // then - every replica persists UploadProgress outside RocksDB
    await("all replicas receive and persist UploadProgress")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              for (final var broker : cluster.brokers().values()) {
                assertThat(partitionOne(broker).getUploadProgress().current()).contains(uploaded);
                final Path progressFile = progressFilePath(broker);
                assertThat(progressFile).isRegularFile();
                assertThat(FileUploadProgress.open(progressFile.getParent()).current())
                    .contains(uploaded);
              }
            });

    // Process additional records strictly beyond targetPosition and wait for every replica to
    // process and export them so only UploadProgress caps compaction at uploadedIndex.
    try (final CamundaClient client = cluster.newClientBuilder().build()) {
      for (int i = 0; i < 5; i++) {
        client.newCreateInstanceCommand().bpmnProcessId("process").latestVersion().send().join();
      }
    }
    await("all replicas process and export records beyond uploaded targetPosition")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              for (final var broker : cluster.brokers().values()) {
                assertThat(processedPosition(broker)).isGreaterThan(targetPosition);
                assertThat(exportedPosition(broker)).isGreaterThan(targetPosition);
              }
            });

    // Take fresh snapshots capturing the newer processedPosition and verify every replica unblocks
    // compaction past 0 while NEVER compacting past uploadedIndex.
    await("all replicas take fresh snapshots capped at uploadedIndex")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              triggerSnapshotsOnAllBrokers();
              for (final var broker : cluster.brokers().values()) {
                final var snapshot = partitionOne(broker).getSnapshotStore().getLatestSnapshot();
                assertThat(snapshot).isPresent();
                final var parsedId =
                    FileBasedSnapshotId.ofFileName(snapshot.get().getId()).getOrThrow();
                assertThat(parsedId.getProcessedPosition()).isGreaterThan(targetPosition);
                assertThat(parsedId.getIndex())
                    .isGreaterThan(0L)
                    .isLessThanOrEqualTo(uploadedIndex);
              }
            });

    // Verify UploadProgress is stored outside RocksDB snapshots
    for (final var broker : cluster.brokers().values()) {
      final var snapshot = partitionOne(broker).getSnapshotStore().getLatestSnapshot();
      assertThat(snapshot).isPresent();
      assertThat(snapshot.get().getPath().resolve(FileUploadProgress.PROGRESS_FILE_NAME))
          .doesNotExist();
    }

    // Restart a follower and verify UploadProgress survives reboot from its local file
    final var followerBroker =
        cluster.brokers().values().stream()
            .filter(b -> partitionOne(b).getCurrentRole().join() == Role.FOLLOWER)
            .findFirst()
            .orElseThrow();
    final Path followerProgressFile = progressFilePath(followerBroker);
    followerBroker.stop();
    followerBroker.start();
    cluster.awaitCompleteTopology();

    assertThat(partitionOne(followerBroker).getUploadProgress().current()).contains(uploaded);

    // Disable log-upload-interval on that broker and restart -> local progress file must be deleted
    followerBroker.stop();
    followerBroker.withUnifiedConfig(
        cfg -> cfg.getData().getPrimaryStorage().getBackup().setLogUploadInterval(null));
    followerBroker.start();
    cluster.awaitCompleteTopology();

    assertThat(partitionOne(followerBroker).getUploadProgress().current()).isEmpty();
    assertThat(followerProgressFile).doesNotExist();
  }

  private void triggerSnapshotsOnAllBrokers() {
    for (final var broker : cluster.brokers().values()) {
      PartitionsActuator.of(broker).takeSnapshot();
    }
  }

  private static ZeebePartition partitionOne(final TestStandaloneBroker broker) {
    return broker
        .bean(Broker.class)
        .getBrokerContext()
        .getPartitionManager()
        .getZeebePartitions()
        .stream()
        .filter(p -> p.getPartitionId() == 1)
        .findFirst()
        .orElseThrow();
  }

  private static RaftPartition raftPartitionOne(final TestStandaloneBroker broker) {
    final var raft =
        broker.bean(Broker.class).getBrokerContext().getPartitionManager().getRaftPartition(1);
    assertThat(raft).isNotNull();
    return raft;
  }

  private static Path progressFilePath(final TestStandaloneBroker broker) {
    return raftPartitionOne(broker)
        .dataDirectory()
        .toPath()
        .resolve(FileUploadProgress.PROGRESS_FILE_NAME);
  }

  private static long processedPosition(final TestStandaloneBroker broker) {
    final var status = PartitionsActuator.of(broker).query().get(1);
    return status != null && status.processedPosition() != null ? status.processedPosition() : -1L;
  }

  private static long exportedPosition(final TestStandaloneBroker broker) {
    final var status = PartitionsActuator.of(broker).query().get(1);
    return status != null && status.exportedPosition() != null ? status.exportedPosition() : -1L;
  }

  private static long snapshotIndex(final TestStandaloneBroker broker) {
    final var status = PartitionsActuator.of(broker).query().get(1);
    if (status == null || status.snapshotId() == null) {
      return -1L;
    }
    return FileBasedSnapshotId.ofFileName(status.snapshotId()).getOrThrow().getIndex();
  }
}
