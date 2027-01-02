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

import io.camunda.client.CamundaClient;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup.BackupStoreType;
import io.camunda.management.backups.StateCode;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupConfig;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupStore;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.management.BackupMetadataSyncer;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.BackupFormatGate;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.actuator.PartitionsActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

/**
 * End-to-end broker integration test verifying streaming backup lightweight manifests, background
 * {@link io.camunda.zeebe.backup.upload.SnapshotUploader} archiving, skipped synchronous {@code
 * forceSnapshot()}, and continuous range tracking with decoupled {@code firstLogPosition}.
 */
@ZeebeIntegration
final class StreamingSnapshotAndManifestIT {

  private static final int PARTITION_ID = 1;
  private static final String CLUSTER_ID = "it-streaming-snapshots";
  private static final String TENANT_ID = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;

  @TempDir private static Path tempDir;
  private final Path backupDir = tempDir.resolve(UUID.randomUUID().toString());

  private final BackupStore fsStore =
      FilesystemBackupStore.of(
          new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build());

  @TestZeebe(autoStart = false)
  private final TestStandaloneBroker broker = new TestStandaloneBroker();

  private void configureStore(final Camunda cfg) {
    cfg.getCluster().setClusterId(CLUSTER_ID);
    cfg.getData().setSnapshotPeriod(Duration.ofMinutes(15));
    final var backup = cfg.getData().getPrimaryStorage().getBackup();
    backup.setStore(BackupStoreType.FILESYSTEM);
    backup.getFilesystem().setBasePath(backupDir.toString());
  }

  private void configurePeriodicUploads(final Camunda cfg) {
    configureStore(cfg);
    final var backup = cfg.getData().getPrimaryStorage().getBackup();
    backup.setContinuous(true);
    backup.setLogUploadInterval(Duration.ofMillis(200));
  }

  private void configureOnDemandUploads(final Camunda cfg, final boolean continuous) {
    configureStore(cfg);
    final var storage = cfg.getData().getPrimaryStorage();
    storage.getBackup().setContinuous(continuous);
    // Keep segments small so the workload spans several segments before compaction.
    storage.getLogStream().setLogSegmentSize(DataSize.ofKilobytes(128));
    cfg.getCluster().getNetwork().setMaxMessageSize(DataSize.ofKilobytes(32));
    cfg.getCluster().getRaft().setPreferSnapshotReplicationThreshold(0);
  }

  private static TestCluster replicatedCluster(final Consumer<Camunda> configure) {
    return TestCluster.builder()
        .withBrokersCount(2)
        .withPartitionsCount(1)
        .withReplicationFactor(2)
        .withEmbeddedGateway(true)
        .withBrokerConfig(
            node ->
                node.withSecondaryStorageType(SecondaryStorageType.none)
                    .withUnifiedConfig(configure))
        .build();
  }

  private static TestStandaloneBroker follower(
      final TestCluster cluster, final TestStandaloneBroker leader) {
    return cluster.brokers().values().stream()
        .filter(node -> node != leader)
        .findFirst()
        .orElseThrow();
  }

  @AfterEach
  void closeStore() {
    fsStore.closeAsync().join();
  }

  @Test
  void shouldTakeLightweightManifestBackupsAndReuseBackgroundArchivedSnapshots() throws Exception {
    // given
    broker
        .withSecondaryStorageType(SecondaryStorageType.none)
        .withUnifiedConfig(this::configurePeriodicUploads);
    broker.start().awaitCompleteTopology();
    final var backupActuator = BackupActuator.of(broker);
    final var partitionsActuator = PartitionsActuator.of(broker);
    final ObjectStore objectStore = fsStore.objectStore();
    final var snapshotArchive = new SnapshotArchive(objectStore);
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final UUID expectedHistoryId = DeterministicHistorySupplier.historyId(CLUSTER_ID, TENANT_ID);

    try (final CamundaClient client = broker.newClientBuilder().build()) {
      client
          .newDeployResourceCommand()
          .addProcessModel(
              Bpmn.createExecutableProcess("streaming-snap-it").startEvent().endEvent().done(),
              "streaming-snap-it.bpmn")
          .send()
          .join();
      createInstances(client, 3);
      final String snapshotBeforeBackup1 =
          partitionsActuator.query().get(PARTITION_ID).snapshotId();
      if (snapshotBeforeBackup1 != null) {
        // Let the background uploader archive this snapshot, so backup 1 reuses it instead of
        // uploading it on demand.
        await("background SnapshotUploader archives the snapshot taken before backup 1")
            .atMost(Duration.ofSeconds(30))
            .untilAsserted(
                () ->
                    assertThat(snapshotArchive.getManifest(logId, snapshotBeforeBackup1))
                        .isPresent());
      }

      // when - take backup 1 without triggering a manual snapshot
      final long backupId1 = takeAndAwaitBackup(backupActuator);

      // then - backup 1 completed WITHOUT forcing a new local snapshot and WITHOUT contents/
      assertThat(partitionsActuator.query().get(PARTITION_ID).snapshotId())
          .isEqualTo(snapshotBeforeBackup1);
      assertContentsDirectoryEmpty();

      final BackupStatus status1 =
          fsStore.getStatus(new BackupIdentifierImpl(0, PARTITION_ID, backupId1)).join();
      assertThat(status1.statusCode()).isEqualTo(BackupStatusCode.COMPLETED);
      final var desc1 = status1.descriptor().orElseThrow();
      assertThat(desc1.snapshotId())
          .isEqualTo(
              snapshotBeforeBackup1 == null
                  ? Optional.empty()
                  : Optional.of(snapshotBeforeBackup1));
      if (snapshotBeforeBackup1 == null || snapshotIndex(snapshotBeforeBackup1) == 0L) {
        assertThat(desc1.firstLogPosition()).hasValue(1L);
      } else {
        // A snapshot taken after the workload started, for example by the startup migration, can
        // let backup 1 start after the beginning of the log, but never after its checkpoint.
        assertThat(desc1.firstLogPosition().orElseThrow())
            .isBetween(1L, desc1.checkpointPosition());
      }
      assertThat(desc1.historyId()).contains(expectedHistoryId);
      assertThat(desc1.clusterId()).contains(CLUSTER_ID);
      assertThat(desc1.tenantId()).contains(TENANT_ID);
      assertThat(objectStore.list(logId.segmentsPrefix(expectedHistoryId), null, 1000))
          .isNotEmpty();
      final long backup1MaxUploadedIndex = maxUploadedIndex(objectStore, logId, expectedHistoryId);

      // when - advance the log across two uploaded .seg batches after backup 1 so the snapshot's
      // index (and thus backup 2's retained .seg tail) starts strictly after a full post-backup-1
      // segment, guaranteeing desc2.firstLogPosition > desc1.checkpointPosition + 1.
      createInstances(client, 3);
      final long postBackup1UploadedIndex =
          await("first post-backup-1 workload segment uploaded")
              .atMost(Duration.ofSeconds(30))
              .until(
                  () -> maxUploadedIndex(objectStore, logId, expectedHistoryId),
                  idx -> idx > backup1MaxUploadedIndex);
      createInstances(client, 3);
      await("second post-backup-1 workload segment uploaded")
          .atMost(Duration.ofSeconds(30))
          .until(
              () -> maxUploadedIndex(objectStore, logId, expectedHistoryId),
              idx -> idx > postBackup1UploadedIndex);
      // takeSnapshot() only schedules a snapshot, so it is requested once and then only observed:
      // requesting it while polling would take more snapshots right before backups 2 and 3.
      partitionsActuator.takeSnapshot();
      final String snapshotId =
          await("new local snapshot persisted past first post-backup-1 segment")
              .atMost(Duration.ofSeconds(30))
              .pollInterval(Duration.ofMillis(200))
              .until(
                  () -> partitionsActuator.query().get(PARTITION_ID).snapshotId(),
                  id ->
                      Objects.nonNull(id)
                          && !id.equals(snapshotBeforeBackup1)
                          && snapshotIndex(id) > postBackup1UploadedIndex);

      await("background SnapshotUploader archives snapshot into SnapshotArchive")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () -> assertThat(snapshotArchive.getManifest(logId, snapshotId)).isPresent());

      // Advance log past snapshot so the archived snapshot strictly precedes backup 2 & 3
      createInstances(client, 3);
      final long backupId2 = takeAndAwaitBackup(backupActuator);
      createInstances(client, 3);
      final long backupId3 = takeAndAwaitBackup(backupActuator);

      // then - backups 2 and 3 reuse the archived snapshot, skip contents/, and form one range
      assertContentsDirectoryEmpty();
      assertThat(partitionsActuator.query().get(PARTITION_ID).snapshotId()).isEqualTo(snapshotId);

      final var desc2 =
          fsStore
              .getStatus(new BackupIdentifierImpl(0, PARTITION_ID, backupId2))
              .join()
              .descriptor()
              .orElseThrow();
      final var desc3 =
          fsStore
              .getStatus(new BackupIdentifierImpl(0, PARTITION_ID, backupId3))
              .join()
              .descriptor()
              .orElseThrow();
      assertThat(desc2.snapshotId()).contains(snapshotId);
      assertThat(desc3.snapshotId()).contains(snapshotId);
      assertThat(desc2.firstLogPosition().orElse(-1L))
          .isGreaterThan(desc1.checkpointPosition() + 1L);
      assertThat(desc2.historyId()).contains(expectedHistoryId);
      assertThat(desc3.historyId()).contains(expectedHistoryId);

      // Verify metadata.json has clusterId/tenantId and one continuous range [backupId1..backupId3]
      await("backup metadata synced with contiguous range and cluster/tenant identity")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () -> {
                final byte[] rawMeta =
                    fsStore.loadBackupMetadata(PARTITION_ID).join().orElseThrow();
                final BackupMetadata metadata =
                    BackupMetadataSyncer.MAPPER.readValue(rawMeta, BackupMetadata.class);
                assertThat(metadata.clusterId()).contains(CLUSTER_ID);
                assertThat(metadata.tenantId()).contains(TENANT_ID);
                assertThat(metadata.ranges())
                    .singleElement()
                    .satisfies(
                        range -> {
                          assertThat(range.start()).isEqualTo(backupId1);
                          assertThat(range.end()).isEqualTo(backupId3);
                        });
                // Backup 2 and 3 must persist explicit contiguity so RestorePointResolver accepts
                // the continuous range even though backup 2's standalone firstLogPosition exceeds
                // backup 1's checkpointPosition + 1.
                assertThat(metadata.checkpoints())
                    .filteredOn(cp -> cp.checkpointId() == backupId2)
                    .singleElement()
                    .satisfies(cp -> assertThat(cp.isExplicitlyContiguous()).isTrue());
                assertThat(metadata.checkpoints())
                    .filteredOn(cp -> cp.checkpointId() == backupId3)
                    .singleElement()
                    .satisfies(cp -> assertThat(cp.isExplicitlyContiguous()).isTrue());
              });

      // Verify snapshot upload metrics are registered and healthy
      final var registry = broker.bean(MeterRegistry.class);
      assertThat(registry.find("zeebe.backup.snapshot.upload.snapshots").counters())
          .anySatisfy(counter -> assertThat(counter.count()).isGreaterThanOrEqualTo(1.0));
      assertThat(registry.find("zeebe.backup.snapshot.upload.errors").counters())
          .allSatisfy(counter -> assertThat(counter.count()).isZero());
      assertThat(registry.find("zeebe.backup.snapshot.uploaded.age.seconds").gauges())
          .anySatisfy(gauge -> assertThat(gauge.value()).isGreaterThanOrEqualTo(0.0));
    }
  }

  private static ZeebePartition promoteWithOnDemandUploads(
      final TestCluster cluster, final TestStandaloneBroker follower) {
    final var manager = follower.bean(Broker.class).getBrokerContext().getPartitionManager();
    final var partition =
        manager.getZeebePartitions().stream()
            .filter(p -> p.getPartitionId() == PARTITION_ID)
            .findFirst()
            .orElseThrow();
    partition.setBackupFormatGateForNextTransition(BackupFormatGate.alwaysNewLayout()).join();
    final var server = manager.getRaftPartition(PARTITION_ID).getServer();
    assertThat(server.anoint()).succeedsWithin(Duration.ofSeconds(15));
    await()
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () -> assertThat(cluster.leaderForPartition(PARTITION_ID)).isSameAs(follower));
    return partition;
  }

  private static void fillSegments(final CamundaClient client) {
    final var variables = Map.of("payload", "x".repeat(8192));
    for (int i = 0; i < 60; i++) {
      client
          .newPublishMessageCommand()
          .messageName("compact")
          .correlationKey(String.valueOf(i))
          .variables(variables)
          .timeToLive(Duration.ZERO)
          .send()
          .join();
    }
  }

  private static long journalHead(final TestStandaloneBroker node) {
    final var manager = node.bean(Broker.class).getBrokerContext().getPartitionManager();
    try (final var reader = manager.getRaftPartition(PARTITION_ID).getServer().openReader()) {
      return reader.reset();
    }
  }

  @Test
  void shouldRestoreContinuousOnDemandRangeAcrossPromotion() throws Exception {
    // given - two gated leaders with no periodic log uploads
    final List<String> before;
    final List<String> between;
    final List<String> after;
    final long firstId;
    final long secondId;
    try (final var cluster = replicatedCluster(cfg -> configureOnDemandUploads(cfg, true))) {
      cluster.start().awaitCompleteTopology();
      final var second = cluster.leaderForPartition(PARTITION_ID);
      final var first = follower(cluster, second);
      final var previous = promoteWithOnDemandUploads(cluster, first);
      try (final var client = cluster.newClientBuilder().build()) {
        MarkerRestoreSupport.deployProcess(client);
        before = MarkerRestoreSupport.createInstances(client, 1);
        fillSegments(client);
        firstId = MarkerRestoreSupport.takeAndAwaitBackup(BackupActuator.of(first));
        assertThat(streamingBackup(first, firstId).descriptor().orElseThrow().snapshotId())
            .isPresent();
      }
      final long firstTail = previous.getUploadProgress().verified().orElseThrow().index();

      // when - the new leader has to verify the existing store tail for itself
      final var current = promoteWithOnDemandUploads(cluster, second);
      assertThat(current.getUploadProgress().verified()).isEmpty();
      final var partitions = PartitionsActuator.of(second);
      try (final var client = cluster.newClientBuilder().build()) {
        between = MarkerRestoreSupport.createInstances(client, 1);
        await("compact the journal without losing the bridge")
            .atMost(Duration.ofSeconds(30))
            .untilAsserted(
                () -> {
                  partitions.takeSnapshot();
                  assertThat(journalHead(second)).isBetween(2L, firstTail + 1);
                });
        secondId = MarkerRestoreSupport.takeAndAwaitBackup(BackupActuator.of(second));
        assertThat(streamingBackup(second, secondId).descriptor().orElseThrow().snapshotId())
            .isPresent();
        after = MarkerRestoreSupport.createInstances(client, 1);
      }
      assertThat(previous.getUploadProgress().verified()).isEmpty();
      assertThat(current.getUploadProgress().verified().orElseThrow().index())
          .isGreaterThan(firstTail);
      assertThat(MarkerRestoreSupport.storedMetadata(fsStore, PARTITION_ID).ranges())
          .singleElement()
          .satisfies(
              range -> {
                assertThat(range.start()).isEqualTo(firstId);
                assertThat(range.end()).isEqualTo(secondId);
              });
    }

    // then - replay from the first snapshot through the second leader's checkpoint
    broker.withSecondaryStorageType(SecondaryStorageType.none).start().awaitCompleteTopology();
    MarkerRestoreSupport.restoreWithRestoreApp(
        broker,
        backupDir,
        1,
        MarkerRestoreSupport.checkpointTimestamp(fsStore, firstId),
        MarkerRestoreSupport.checkpointTimestamp(fsStore, secondId));
    MarkerRestoreSupport.assertOnlyInstancesRestored(
        broker, Stream.concat(before.stream(), between.stream()).toList(), after);
  }

  @Test
  void shouldRestoreFirstContinuousOnDemandBackupAfterPriorCompaction() throws Exception {
    // given - both replicas compacted their journals before continuous backups were enabled
    final List<String> before;
    final List<String> after;
    final long backupId;
    try (final var cluster =
        replicatedCluster(
            cfg -> {
              configureOnDemandUploads(cfg, false);
              cfg.getData().getExport().setDistributionInterval(Duration.ofMillis(100));
            })) {
      // keep the data across the restart
      for (final var node : cluster.brokers().values()) {
        node.withWorkingDirectory(Files.createTempDirectory(tempDir, "broker"));
      }
      cluster.start().awaitCompleteTopology();
      try (final var client = cluster.newClientBuilder().build()) {
        MarkerRestoreSupport.deployProcess(client);
        before = MarkerRestoreSupport.createInstances(client, 1);
        fillSegments(client);
      }
      for (final var node : cluster.brokers().values()) {
        await("compact the journal")
            .atMost(Duration.ofSeconds(30))
            .untilAsserted(
                () -> {
                  PartitionsActuator.of(node).takeSnapshot();
                  assertThat(journalHead(node)).isGreaterThan(1L);
                });
      }
      cluster.shutdown();
      cluster
          .brokers()
          .values()
          .forEach(
              node ->
                  node.withUnifiedConfig(
                      cfg -> cfg.getData().getPrimaryStorage().getBackup().setContinuous(true)));
      cluster.start().awaitCompleteTopology();
      final var leader = follower(cluster, cluster.leaderForPartition(PARTITION_ID));
      promoteWithOnDemandUploads(cluster, leader);
      assertThat(journalHead(leader)).isGreaterThan(1L);
      final var previousSnapshot =
          PartitionsActuator.of(leader).query().get(PARTITION_ID).snapshotId();

      // when
      backupId = MarkerRestoreSupport.takeAndAwaitBackup(BackupActuator.of(leader));
      try (final var client = cluster.newClientBuilder().build()) {
        after = MarkerRestoreSupport.createInstances(client, 1);
      }

      // then - exporter progress is known although the index did not advance
      final var snapshotId =
          streamingBackup(leader, backupId).descriptor().orElseThrow().snapshotId().orElseThrow();
      final var manifest =
          new SnapshotArchive(fsStore.objectStore())
              .getManifest(new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID), snapshotId)
              .orElseThrow();
      assertThat(manifest.index()).isPositive().isEqualTo(snapshotIndex(previousSnapshot));
      assertThat(manifest.minExportedPosition()).isPositive().isLessThan(Long.MAX_VALUE);
    }

    // then - the restored exporter finds the records it resumes from
    broker
        .withSecondaryStorageType(SecondaryStorageType.none)
        .withRecordingExporter(true)
        .start()
        .awaitCompleteTopology();
    MarkerRestoreSupport.restoreBackupWithRestoreApp(broker, backupDir, 1, backupId);
    MarkerRestoreSupport.assertOnlyInstancesRestored(broker, before, after);
  }

  @Test
  void shouldRestoreEachOnDemandBackupAfterCompactionBetweenCheckpoints() throws Exception {
    // given - enable only the test partition's gate, before it installs its leader services
    final List<String> before;
    final List<String> between;
    final List<String> after;
    final long firstId = 1L;
    final long secondId = 2L;
    try (final var cluster = replicatedCluster(cfg -> configureOnDemandUploads(cfg, false))) {
      cluster.start().awaitCompleteTopology();
      final var follower = follower(cluster, cluster.leaderForPartition(PARTITION_ID));
      final var partition = promoteWithOnDemandUploads(cluster, follower);
      final var partitions = PartitionsActuator.of(follower);
      try (final var client = cluster.newClientBuilder().build()) {
        MarkerRestoreSupport.deployProcess(client);
        before = MarkerRestoreSupport.createInstances(client, 1);
        final long firstSnapshot = takeOnDemandBackup(follower, firstId);
        final var firstTail = partition.getUploadProgress().verified().orElseThrow().index();
        assertThat(firstTail).isGreaterThan(firstSnapshot);
        final var stored = fsStore.objectStore().list("", null, 1000);

        // when - advance and compact the actual journal past the first backup
        fillSegments(client);
        await("compact past the uploaded tail")
            .atMost(Duration.ofSeconds(30))
            .untilAsserted(
                () -> {
                  partitions.takeSnapshot();
                  assertThat(journalHead(follower)).isGreaterThan(firstTail + 1);
                });
        assertThat(fsStore.objectStore().list("", null, 1000)).isEqualTo(stored);
        between = MarkerRestoreSupport.createInstances(client, 1);
        final long secondSnapshot = takeOnDemandBackup(follower, secondId);
        assertThat(secondSnapshot).isGreaterThan(firstTail);
        assertThat(partition.getUploadProgress().verified().orElseThrow().contiguous()).isFalse();
        assertContentsDirectoryEmpty();
        after = MarkerRestoreSupport.createInstances(client, 1);
      }
    }

    // then - restore each ID alone into an empty broker, checking process state on both sides
    broker.withSecondaryStorageType(SecondaryStorageType.none).start().awaitCompleteTopology();
    MarkerRestoreSupport.restoreBackupWithRestoreApp(broker, backupDir, 1, firstId);
    MarkerRestoreSupport.assertOnlyInstancesRestored(
        broker, before, Stream.concat(between.stream(), after.stream()).toList());
    MarkerRestoreSupport.restoreBackupWithRestoreApp(broker, backupDir, 1, secondId);
    MarkerRestoreSupport.assertOnlyInstancesRestored(
        broker, Stream.concat(before.stream(), between.stream()).toList(), after);
  }

  @Test
  void shouldFailOnlyInProgressStreamingBackupsAfterLeaderChange() throws Exception {
    // given
    try (final var cluster = replicatedCluster(this::configurePeriodicUploads)) {
      cluster.start().awaitCompleteTopology();
      final var leader = cluster.leaderForPartition(PARTITION_ID);
      final var follower = follower(cluster, leader);
      final var completed = takeStreamingBackupOn(leader);
      final long completedId = completed.id().checkpointId();

      // Seed an unfinished manifest below the committed checkpoint instead of racing completion.
      final var unfinished =
          new BackupIdentifierImpl(completed.id().nodeId(), PARTITION_ID, completedId - 1);
      final var empty = new NamedFileSetImpl(Map.of());
      fsStore
          .saveInProgress(
              new BackupImpl(unfinished, completed.descriptor().orElseThrow(), empty, empty))
          .join();
      assertThat(fsStore.getStatus(unfinished).join().statusCode())
          .isEqualTo(BackupStatusCode.IN_PROGRESS);

      // when
      final var partitionManager =
          follower.bean(Broker.class).getBrokerContext().getPartitionManager();
      assertThat(partitionManager.getRaftPartition(PARTITION_ID).getServer().anoint())
          .succeedsWithin(Duration.ofSeconds(15));

      // then
      final var actuator = BackupActuator.of(follower);
      await()
          .atMost(Duration.ofSeconds(30))
          .ignoreExceptions()
          .untilAsserted(
              () -> {
                assertThat(cluster.leaderForPartition(PARTITION_ID)).isSameAs(follower);
                assertThat(actuator.status(unfinished.checkpointId()).getState())
                    .isEqualTo(StateCode.FAILED);
              });
      assertThat(actuator.status(completedId).getState()).isEqualTo(StateCode.COMPLETED);
      takeStreamingBackupOn(follower);
      assertContentsDirectoryEmpty();
    }
  }

  /** Returns the snapshot index whose replay suffix the backup uploaded. */
  private long takeOnDemandBackup(final TestStandaloneBroker leader, final long backupId) {
    final var actuator = BackupActuator.of(leader);
    actuator.take(backupId);
    awaitCompleted(actuator, backupId);
    final var descriptor = streamingBackup(leader, backupId).descriptor().orElseThrow();
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
    final var tail =
        new BackupLogView(fsStore.objectStore())
            .latestSegmentWithRecords(logId, descriptor.historyId().orElseThrow(), 0L)
            .orElseThrow();
    final long snapshotIndex = snapshotIndex(descriptor.snapshotId().orElseThrow());
    assertThat(tail.footer().indices().first()).isEqualTo(snapshotIndex + 1L);
    return snapshotIndex;
  }

  private BackupStatus takeStreamingBackupOn(final TestStandaloneBroker leader) {
    return streamingBackup(leader, takeAndAwaitBackup(BackupActuator.of(leader)));
  }

  private BackupStatus streamingBackup(final TestStandaloneBroker leader, final long backupId) {
    final var id =
        new BackupIdentifierImpl(Integer.parseInt(leader.nodeId().id()), PARTITION_ID, backupId);
    final var status = fsStore.getStatus(id).join();
    assertThat(status.descriptor().orElseThrow().historyId()).isPresent();
    return status;
  }

  private void createInstances(final CamundaClient client, final int count) {
    for (int i = 0; i < count; i++) {
      client
          .newCreateInstanceCommand()
          .bpmnProcessId("streaming-snap-it")
          .latestVersion()
          .send()
          .join();
    }
  }

  private static long takeAndAwaitBackup(final BackupActuator backupActuator) {
    final long backupId = backupActuator.take().getBackupId();
    awaitCompleted(backupActuator, backupId);
    return backupId;
  }

  private static void awaitCompleted(final BackupActuator backupActuator, final long backupId) {
    await("backup %d reaches COMPLETED".formatted(backupId))
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(backupActuator.status(backupId).getState())
                    .isEqualTo(StateCode.COMPLETED));
  }

  private static long maxUploadedIndex(
      final ObjectStore objectStore, final LogId logId, final UUID historyId) {
    return objectStore.list(logId.segmentsPrefix(historyId), null, 1000).stream()
        .map(obj -> BackupSegmentKey.tryParse(obj.key()))
        .flatMap(Optional::stream)
        .mapToLong(BackupSegmentKey::lastIndex)
        .max()
        .orElse(-1L);
  }

  private static long snapshotIndex(final String snapshotId) {
    return Long.parseLong(snapshotId.substring(0, snapshotId.indexOf('-')));
  }

  private void assertContentsDirectoryEmpty() throws Exception {
    final Path contentsDir = backupDir.resolve("contents");
    if (Files.exists(contentsDir)) {
      try (final var entries = Files.list(contentsDir)) {
        assertThat(entries).isEmpty();
      }
    }
  }
}
