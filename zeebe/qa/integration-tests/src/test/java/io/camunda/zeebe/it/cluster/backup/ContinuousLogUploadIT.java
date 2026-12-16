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
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup.BackupStoreType;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupConfig;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupStore;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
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
import io.camunda.zeebe.stream.impl.StreamProcessor.Phase;
import io.camunda.zeebe.util.FileUtil;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.util.unit.DataSize;

@ZeebeIntegration
final class ContinuousLogUploadIT {

  private static final Duration LOG_UPLOAD_INTERVAL = Duration.ofMillis(250);

  @TempDir private static Path backupDir;

  // each test gets its own history in the shared backup directory
  private final String clusterId = "it-streaming-" + UUID.randomUUID();

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(3)
          .withPartitionsCount(1)
          .withReplicationFactor(3)
          .withEmbeddedGateway(true)
          .withBrokerConfig(this::configureBroker)
          .build();

  private void configureBroker(final TestStandaloneBroker broker) {
    broker
        .withSecondaryStorageType(SecondaryStorageType.none)
        .withUnifiedConfig(
            cfg -> {
              cfg.getCluster().setClusterId(clusterId);
              final var backup = cfg.getData().getPrimaryStorage().getBackup();
              backup.setStore(BackupStoreType.FILESYSTEM);
              backup.getFilesystem().setBasePath(backupDir.toString());
              backup.setContinuous(true);
              backup.setLogUploadInterval(LOG_UPLOAD_INTERVAL);
              cfg.getData().getExport().setDistributionInterval(Duration.ofMillis(200));
              // small segments and no replication threshold, so a snapshot visibly compacts
              cfg.getData()
                  .getPrimaryStorage()
                  .getLogStream()
                  .setLogSegmentSize(DataSize.ofKilobytes(128));
              cfg.getCluster().getNetwork().setMaxMessageSize(DataSize.ofKilobytes(32));
              cfg.getCluster().getRaft().setPreferSnapshotReplicationThreshold(0);
              cfg.getData()
                  .getPrimaryStorage()
                  .getDisk()
                  .setMonitoringInterval(Duration.ofMillis(100));
            });
  }

  @Test
  void shouldStreamContinuousLogSegmentsAcrossFailoverAndOutageRecovery() throws Exception {
    // given
    final var fsStore =
        FilesystemBackupStore.of(
            new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build());
    try {
      final ObjectStore objectStore = fsStore.objectStore();
      final var leaderBefore = cluster.leaderForPartition(1);
      final String tenantId = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
      final var logId = new LogId(clusterId, tenantId, 1);
      final UUID historyId = DeterministicHistorySupplier.historyId(clusterId, tenantId);

      // when - deploy and create instances
      try (final CamundaClient client = cluster.newClientBuilder().build()) {
        client
            .newDeployResourceCommand()
            .addProcessModel(
                Bpmn.createExecutableProcess("streaming-it").startEvent().endEvent().done(),
                "streaming-it.bpmn")
            .send()
            .join();
        for (int i = 0; i < 5; i++) {
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("streaming-it")
              .latestVersion()
              .send()
              .join();
        }
      }

      // then - manifest, segments, and replicated UploadProgress advance on all replicas
      await("history manifest, segments, and replicated UploadProgress advance on all replicas")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () -> {
                final long processedPos = processedPosition(cluster.leaderForPartition(1));
                assertThat(processedPos).isGreaterThan(1L);

                assertThat(objectStore.head(logId.historyManifestKey(historyId))).isPresent();
                final var segs = objectStore.list(logId.segmentsPrefix(historyId), null, 1000);
                assertThat(segs).isNotEmpty();

                for (final var broker : cluster.brokers().values()) {
                  final var progress = partitionOne(broker).getUploadProgress().current();
                  assertThat(progress).isPresent();
                  assertThat(progress.get().historyId()).isEqualTo(historyId.toString());
                  assertThat(progress.get().contiguous()).isTrue();
                  assertThat(progress.get().position()).isPresent();
                  assertThat(progress.get().position().getAsLong())
                      .isGreaterThanOrEqualTo(processedPos);
                }
              });

      final var manifest =
          HistoryManifest.fromJson(
              objectStore.get(logId.historyManifestKey(historyId)).orElseThrow());
      assertThat(manifest.historyId()).isEqualTo(historyId);
      assertThat(manifest.partitionId()).isEqualTo(1);

      final UploadedPosition beforeFailover =
          partitionOne(cluster.leaderForPartition(1)).getUploadProgress().current().orElseThrow();

      // when - stop current leader and write post-failover instances
      final var oldLeaderId = leaderBefore.nodeId();
      leaderBefore.stop();

      final var newLeaderRef =
          new java.util.concurrent.atomic.AtomicReference<TestStandaloneBroker>();
      await("new leader elected for partition 1")
          .atMost(Duration.ofSeconds(30))
          .ignoreExceptions()
          .untilAsserted(
              () -> {
                final var elected = cluster.leaderForPartition(1);
                assertThat(elected.nodeId()).isNotEqualTo(oldLeaderId);
                newLeaderRef.set(elected);
              });

      try (final CamundaClient client = newLeaderRef.get().newClientBuilder().build()) {
        for (int i = 0; i < 5; i++) {
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("streaming-it")
              .latestVersion()
              .send()
              .join();
        }
      }

      // then - new leader resumes contiguously
      await("new leader uploads post-failover records contiguously")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () -> {
                final var newLeader = cluster.leaderForPartition(1);
                final var progress = partitionOne(newLeader).getUploadProgress().current();
                assertThat(progress).isPresent();
                assertThat(progress.get().index()).isGreaterThan(beforeFailover.index());
                assertThat(progress.get().contiguous()).isTrue();
                assertThat(progress.get().position().orElseThrow())
                    .isGreaterThanOrEqualTo(processedPosition(newLeader));
              });

      leaderBefore.start();
      cluster.awaitCompleteTopology();

      // when - the store becomes unreachable for writes
      final var leaderDuringOutage = cluster.leaderForPartition(1);
      final double errorsBeforeOutage = uploadErrorCount(leaderDuringOutage);
      final UploadedPosition beforeOutage =
          partitionOne(leaderDuringOutage).getUploadProgress().current().orElseThrow();
      final long posAfterOutageWrites;
      try (final var ignored = StoreWriteOutage.start()) {
        try (final CamundaClient client = cluster.newClientBuilder().build()) {
          for (int i = 0; i < 5; i++) {
            client
                .newCreateInstanceCommand()
                .bpmnProcessId("streaming-it")
                .latestVersion()
                .send()
                .join();
          }
        }
        await("writes succeed while backup store is unreachable")
            .atMost(Duration.ofSeconds(15))
            .untilAsserted(
                () ->
                    assertThat(processedPosition(cluster.leaderForPartition(1)))
                        .isGreaterThan(beforeOutage.position().orElseThrow()));
        posAfterOutageWrites = processedPosition(cluster.leaderForPartition(1));

        // then - outage metrics rise and upload progress stalls behind processed writes
        await("leader observes upload outage error while store is blocked")
            .atMost(Duration.ofSeconds(15))
            .untilAsserted(
                () -> {
                  final var currentLeader = cluster.leaderForPartition(1);
                  assertThat(uploadErrorCount(currentLeader)).isGreaterThan(errorsBeforeOutage);
                  assertThat(isUploadOutage(currentLeader)).isTrue();
                  final var duringOutage =
                      partitionOne(currentLeader).getUploadProgress().current().orElseThrow();
                  assertThat(duringOutage.position().orElseThrow())
                      .isLessThan(posAfterOutageWrites);
                });
      }

      // then - upload recovers after outage ends and every .seg decodes gap-free
      await("upload recovers and catches up after store outage ends")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () -> {
                final var currentLeader = cluster.leaderForPartition(1);
                assertThat(isUploadOutage(currentLeader)).isFalse();
                final var progress = partitionOne(currentLeader).getUploadProgress().current();
                assertThat(progress).isPresent();
                assertThat(progress.get().contiguous()).isTrue();
                assertThat(progress.get().position().orElseThrow())
                    .isGreaterThanOrEqualTo(posAfterOutageWrites);
              });

      assertSegmentsAreGapFree(objectStore, logId, historyId);
    } finally {
      fsStore.closeAsync().join();
    }
  }

  @Test
  void shouldRecoverFromStoreTailOnFailoverToFollowersWithoutUploadProgress() throws Exception {
    // given - uploads run and every replica received the leader's UploadProgress
    final var fsStore =
        FilesystemBackupStore.of(
            new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build());
    try {
      final ObjectStore objectStore = fsStore.objectStore();
      final String tenantId = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
      final var logId = new LogId(clusterId, tenantId, 1);
      final UUID historyId = DeterministicHistorySupplier.historyId(clusterId, tenantId);
      try (final CamundaClient client = cluster.newClientBuilder().build()) {
        client
            .newDeployResourceCommand()
            .addProcessModel(
                Bpmn.createExecutableProcess("missed-progress-it").startEvent().endEvent().done(),
                "missed-progress-it.bpmn")
            .send()
            .join();
        createInstances(client, "missed-progress-it", 5);
      }
      await("every replica holds the uploaded progress")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () -> {
                final long processedPos = processedPosition(cluster.leaderForPartition(1));
                for (final var broker : cluster.brokers().values()) {
                  final var progress = partitionOne(broker).getUploadProgress().current();
                  assertThat(progress).isPresent();
                  assertThat(progress.get().position().orElseThrow())
                      .isGreaterThanOrEqualTo(processedPos);
                }
              });
      final var oldLeader = cluster.leaderForPartition(1);
      final UploadedPosition beforeFailover =
          partitionOne(oldLeader).getUploadProgress().current().orElseThrow();
      final List<TestStandaloneBroker> followers =
          cluster.brokers().values().stream()
              .filter(broker -> !broker.nodeId().equals(oldLeader.nodeId()))
              .toList();

      // when - the followers restart without the broadcast UploadProgress, as if they missed every
      // broadcast, and the leader fails, so one of them is elected
      for (final var follower : followers) {
        final Path partitionDirectory = partitionDirectory(follower);
        follower.stop();
        FileUploadProgress.deleteFiles(partitionDirectory);
      }
      oldLeader.stop();
      followers.forEach(TestStandaloneBroker::start);
      final var newLeaderRef = new AtomicReference<TestStandaloneBroker>();
      await("a follower without UploadProgress is elected")
          .atMost(Duration.ofSeconds(60))
          .ignoreExceptions()
          .untilAsserted(
              () -> {
                final var elected = cluster.leaderForPartition(1);
                assertThat(elected.nodeId()).isNotEqualTo(oldLeader.nodeId());
                newLeaderRef.set(elected);
              });
      final var newLeader = newLeaderRef.get();
      try (final CamundaClient client = newLeader.newClientBuilder().build()) {
        createInstances(client, "missed-progress-it", 5);
      }

      // then - the new leader recovers from the object store tail and resumes contiguously
      await("new leader resumes uploads contiguously from the store tail")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () -> {
                final var progress = partitionOne(newLeader).getUploadProgress().current();
                assertThat(progress).isPresent();
                assertThat(progress.get().historyId()).isEqualTo(historyId.toString());
                assertThat(progress.get().index()).isGreaterThan(beforeFailover.index());
                assertThat(progress.get().contiguous()).isTrue();
                assertThat(progress.get().position().orElseThrow())
                    .isGreaterThanOrEqualTo(processedPosition(newLeader));
              });
      assertThat(isUploadOutage(newLeader)).isFalse();
      assertSegmentsAreGapFree(objectStore, logId, historyId);

      oldLeader.start();
      cluster.awaitCompleteTopology();
    } finally {
      fsStore.closeAsync().join();
    }
  }

  @Test
  void shouldKeepUploadingWhileProcessingIsPausedOnFullDisk() throws Exception {
    // given - uploads run, so the history's segments directory exists
    final String tenantId = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
    final var logId = new LogId(clusterId, tenantId, 1);
    final UUID historyId = DeterministicHistorySupplier.historyId(clusterId, tenantId);
    final var leader = cluster.leaderForPartition(1);
    try (final CamundaClient client = cluster.newClientBuilder().build()) {
      client
          .newDeployResourceCommand()
          .addProcessModel(
              Bpmn.createExecutableProcess("disk-full-it").startEvent().endEvent().done(),
              "disk-full-it.bpmn")
          .send()
          .join();
    }
    final Path segmentsDir =
        backupDir
            .resolve(BackupStore.STREAMING_DIRECTORY_NAME)
            .resolve(logId.segmentsPrefix(historyId));
    await("first segments are uploaded")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              assertThat(segmentsDir).isDirectory();
              assertThat(partitionOne(leader).getUploadProgress().current()).isPresent();
            });

    // when - the store becomes unreachable while records fill several journal segments
    final var diskSpaceMonitor =
        leader.bean(Broker.class).getBrokerContext().getDiskSpaceUsageMonitor();
    final UploadedPosition heldProgress;
    final long posAfterOutageWrites;
    // the outage ends while processing is paused, so uploads recover during the pause
    try (final var ignored = StoreWriteOutage.start()) {
      try (final CamundaClient client = cluster.newClientBuilder().build()) {
        // each publish returns once the leader processed it
        publishLargeMessages(client, 80);
      }
      posAfterOutageWrites = processedPosition(leader);
      await("leader enters upload outage")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(() -> assertThat(isUploadOutage(leader)).isTrue());
      heldProgress = partitionOne(leader).getUploadProgress().current().orElseThrow();
      assertThat(heldProgress.position().orElseThrow()).isLessThan(posAfterOutageWrites);

      // then - a snapshot of all processed records still cannot compact past UploadProgress
      PartitionsActuator.of(leader).takeSnapshot();
      await("snapshot of the processed records is capped at UploadProgress")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () -> {
                final var snapshot = latestSnapshotId(leader);
                assertThat(snapshot.getProcessedPosition())
                    .isGreaterThanOrEqualTo(posAfterOutageWrites);
                assertThat(snapshot.getIndex()).isLessThanOrEqualTo(heldProgress.index());
              });
      assertThat(journalFirstIndex(leader)).isLessThanOrEqualTo(heldProgress.index());

      // when - the disk fills up, so the leader pauses processing at the watermark
      diskSpaceMonitor.setFreeDiskSpaceSupplier(() -> 0L);
      await("leader pauses processing on full disk")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () -> assertThat(streamProcessorPhase(leader)).isEqualTo(Phase.PAUSED.name()));
    }
    final long processedWhilePaused = processedPosition(leader);

    // then - uploads catch up while processing stays paused
    await("uploads catch up while processing is paused")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              assertThat(isUploadOutage(leader)).isFalse();
              final var progress = partitionOne(leader).getUploadProgress().current();
              assertThat(progress).isPresent();
              assertThat(progress.get().contiguous()).isTrue();
              assertThat(progress.get().position().orElseThrow())
                  .isGreaterThanOrEqualTo(posAfterOutageWrites);
            });
    assertThat(streamProcessorPhase(leader)).isEqualTo(Phase.PAUSED.name());
    assertThat(processedPosition(leader)).isEqualTo(processedWhilePaused);

    // and - a snapshot past the old bound compacts the journal while processing is paused
    await("snapshot past the held UploadProgress compacts the journal")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              PartitionsActuator.of(leader).takeSnapshot();
              assertThat(latestSnapshotId(leader).getIndex()).isGreaterThan(heldProgress.index());
              assertThat(journalFirstIndex(leader)).isGreaterThan(heldProgress.index());
            });
    assertThat(streamProcessorPhase(leader)).isEqualTo(Phase.PAUSED.name());

    // when - disk space is available again
    diskSpaceMonitor.setFreeDiskSpaceSupplier(() -> DataSize.ofGigabytes(100).toBytes());

    // then - processing resumes
    await("leader resumes processing")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> assertThat(streamProcessorPhase(leader)).isEqualTo(Phase.PROCESSING.name()));
    try (final CamundaClient client = cluster.newClientBuilder().build()) {
      client.newCreateInstanceCommand().bpmnProcessId("disk-full-it").latestVersion().send().join();
    }
    await("leader processes new records")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> assertThat(processedPosition(leader)).isGreaterThan(processedWhilePaused));
  }

  private static void createInstances(
      final CamundaClient client, final String processId, final int count) {
    for (int i = 0; i < count; i++) {
      client.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    }
  }

  /** Asserts that the history's segments decode and together cover a gap-free index range. */
  private static void assertSegmentsAreGapFree(
      final ObjectStore objectStore, final LogId logId, final UUID historyId) throws Exception {
    final List<StoredObject> allSegments =
        objectStore.list(logId.segmentsPrefix(historyId), null, 1000);
    assertThat(allSegments).isNotEmpty();

    final List<Long> allIndices = new ArrayList<>();
    for (final StoredObject obj : allSegments) {
      final var key = BackupSegmentKey.tryParse(obj.key()).orElseThrow();
      final var segment =
          BackupSegment.open(
              obj.size(),
              (offset, length) ->
                  objectStore.getRange(obj.key(), offset, Math.toIntExact(length)).orElseThrow());
      assertThat(segment.footer().indices().last()).isEqualTo(key.lastIndex());
      try (final var cursor = segment.openEntriesFrom(0L)) {
        for (var view = cursor.next(); view != null; view = cursor.next()) {
          allIndices.add(view.index());
        }
      }
    }
    final List<Long> distinctSorted = allIndices.stream().distinct().sorted().toList();
    assertThat(distinctSorted).isNotEmpty();
    final long firstIdx = distinctSorted.getFirst();
    final long lastIdx = distinctSorted.getLast();
    assertThat(distinctSorted).hasSize(Math.toIntExact(lastIdx - firstIdx + 1L));
  }

  private static Path partitionDirectory(final TestStandaloneBroker broker) {
    return broker
        .bean(Broker.class)
        .getBrokerContext()
        .getPartitionManager()
        .getRaftPartition(1)
        .dataDirectory()
        .toPath();
  }

  /** Publishes messages with a 4 KiB variable each, filling journal segments quickly. */
  private static void publishLargeMessages(final CamundaClient client, final int count) {
    final var variables = Map.of("payload", "x".repeat(4 * 1024));
    for (int i = 0; i < count; i++) {
      client
          .newPublishMessageCommand()
          .messageName("disk-full-it")
          .correlationKey(String.valueOf(i))
          .variables(variables)
          .timeToLive(Duration.ZERO)
          .send()
          .join();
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

  private static long processedPosition(final TestStandaloneBroker broker) {
    final var status = PartitionsActuator.of(broker).query().get(1);
    return status != null && status.processedPosition() != null ? status.processedPosition() : -1L;
  }

  private static String streamProcessorPhase(final TestStandaloneBroker broker) {
    return PartitionsActuator.of(broker).query().get(1).streamProcessorPhase();
  }

  private static FileBasedSnapshotId latestSnapshotId(final TestStandaloneBroker broker) {
    final var snapshotId = PartitionsActuator.of(broker).query().get(1).snapshotId();
    assertThat(snapshotId).describedAs("persisted snapshot").isNotNull();
    return FileBasedSnapshotId.ofFileName(snapshotId).getOrThrow();
  }

  private static long journalFirstIndex(final TestStandaloneBroker broker) {
    final var raftPartition =
        broker.bean(Broker.class).getBrokerContext().getPartitionManager().getRaftPartition(1);
    try (final var reader = raftPartition.getServer().openReader()) {
      return reader.reset();
    }
  }

  private static double uploadErrorCount(final TestStandaloneBroker broker) {
    final var counter =
        broker.bean(MeterRegistry.class).find("zeebe.backup.log.upload.errors").counter();
    return counter != null ? counter.count() : 0.0;
  }

  private static boolean isUploadOutage(final TestStandaloneBroker broker) {
    final var gauge =
        broker.bean(MeterRegistry.class).find("zeebe.backup.log.upload.outage").gauge();
    return gauge != null && gauge.value() >= 1.0;
  }

  /**
   * Makes every write to the brokers' filesystem object store fail while reads keep working. Writes
   * are staged in the store's staging directory, so replacing it with a regular file fails them,
   * even as root. Unlike the directories objects are written to, which every write creates, only
   * opening a store creates the staging directory, so an in-flight write cannot end the outage
   * early; if opening a store recreated it before the file replaced it, it is moved away again.
   * Writes staged before the outage started fail once they look up their staging file by path, so
   * the displaced directories only hold staging files of failed writes, never published objects.
   */
  private static final class StoreWriteOutage implements AutoCloseable {
    // FilesystemObjectStore.STAGING_DIRECTORY, which is package-private
    private static final String STAGING_DIRECTORY = ".objectstore-staging";

    private final Path staging;
    private final List<Path> displaced = new ArrayList<>();

    private StoreWriteOutage(final Path staging) {
      this.staging = staging;
    }

    static StoreWriteOutage start() throws IOException {
      final var outage =
          new StoreWriteOutage(
              backupDir.resolve(BackupStore.STREAMING_DIRECTORY_NAME).resolve(STAGING_DIRECTORY));
      assertThat(outage.staging).isDirectory();
      outage.replaceStagingWithFile();
      return outage;
    }

    private void replaceStagingWithFile() throws IOException {
      while (true) {
        final var displacedStaging = backupDir.resolve("displaced-staging-" + UUID.randomUUID());
        Files.move(staging, displacedStaging, StandardCopyOption.ATOMIC_MOVE);
        displaced.add(displacedStaging);
        try {
          Files.createFile(staging);
          return;
        } catch (final FileAlreadyExistsException e) {
          // a store was opened in between and recreated the staging directory
        }
      }
    }

    @Override
    public void close() throws IOException {
      Files.delete(staging);
      Files.createDirectories(staging);
      for (final var displacedStaging : displaced) {
        FileUtil.deleteFolder(displacedStaging);
      }
    }
  }
}
