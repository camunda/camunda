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
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.actuator.PartitionsActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@ZeebeIntegration
final class ContinuousLogUploadIT {

  private static final Duration LOG_UPLOAD_INTERVAL = Duration.ofMillis(250);
  private static final String CLUSTER_ID = "it-streaming-cluster";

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
  void shouldStreamContinuousLogSegmentsAcrossFailoverAndOutageRecovery() throws Exception {
    // given
    final var fsStore =
        FilesystemBackupStore.of(
            new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build());
    try {
      final ObjectStore objectStore = fsStore.objectStore();
      final var leaderBefore = cluster.leaderForPartition(1);
      final String tenantId = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
      final var logId = new LogId(CLUSTER_ID, tenantId, 1);
      final UUID historyId = DeterministicHistorySupplier.historyId(CLUSTER_ID, tenantId);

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

      // when - simulate a root-safe store outage by replacing segmentsDir with a regular file
      final Path segmentsDir =
          backupDir
              .resolve(BackupStore.STREAMING_DIRECTORY_NAME)
              .resolve(logId.segmentsPrefix(historyId));
      assertThat(segmentsDir).isDirectory();
      final Path displacedSegmentsDir =
          segmentsDir.resolveSibling(segmentsDir.getFileName() + ".outage-backup");
      final var leaderDuringOutage = cluster.leaderForPartition(1);
      final double errorsBeforeOutage = uploadErrorCount(leaderDuringOutage);
      final UploadedPosition beforeOutage =
          partitionOne(leaderDuringOutage).getUploadProgress().current().orElseThrow();
      final long posAfterOutageWrites;
      Files.move(segmentsDir, displacedSegmentsDir, StandardCopyOption.ATOMIC_MOVE);
      Files.createFile(segmentsDir);
      try {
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
      } finally {
        Files.deleteIfExists(segmentsDir);
        Files.move(displacedSegmentsDir, segmentsDir, StandardCopyOption.ATOMIC_MOVE);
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
    } finally {
      fsStore.closeAsync().join();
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
}
