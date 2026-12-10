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
import io.camunda.configuration.Camunda;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup.BackupStoreType;
import io.camunda.management.backups.PartitionCheckpointState;
import io.camunda.management.backups.StateCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.management.BackupMetadataSyncer;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.cluster.TestRestoreApp;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;

/**
 * Restores a time range up to a marker checkpoint taken after the last backup, which only the log
 * uploaded continuously past that backup holds. Shared by {@link LowRpoMarkerRestoreIT} and {@link
 * MixedLayoutRestoreIT}.
 */
final class MarkerRestoreSupport {

  static final String PROCESS_ID = "process";
  static final String JOB_TYPE = "task";
  static final Duration LOG_UPLOAD_INTERVAL = Duration.ofMillis(200);
  static final Duration CHECKPOINT_INTERVAL = Duration.ofSeconds(2);

  private MarkerRestoreSupport() {}

  /** A continuous filesystem backup store taking a marker every {@link #CHECKPOINT_INTERVAL}. */
  static void configureBackup(final Camunda cfg, final Path backupDir) {
    final var backup = cfg.getData().getPrimaryStorage().getBackup();
    backup.setStore(BackupStoreType.FILESYSTEM);
    backup.getFilesystem().setBasePath(backupDir.toAbsolutePath().toString());
    backup.setContinuous(true);
    backup.setCheckpointInterval(CHECKPOINT_INTERVAL);
  }

  static void deployProcess(final CamundaClient client) {
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(PROCESS_ID)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(JOB_TYPE))
                .endEvent()
                .done(),
            "process.bpmn")
        .send()
        .join();
  }

  static List<Long> createInstances(final CamundaClient client, final int partitionCount) {
    return InProcessRestoreTestUtil.createInstancesOnEveryPartition(
        client, PROCESS_ID, partitionCount);
  }

  static long takeAndAwaitBackup(final BackupActuator backupActuator) {
    final long backupId = Objects.requireNonNull(backupActuator.take().getBackupId());
    await("backup %d is completed".formatted(backupId))
        .timeout(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(backupActuator.status(backupId).getState())
                    .isEqualTo(StateCode.COMPLETED));
    InProcessRestoreTestUtil.awaitBackupInMetadata(backupActuator, backupId);
    return backupId;
  }

  /** The id of the latest checkpoint any partition has taken. */
  static long latestCheckpointId(final BackupActuator backupActuator) {
    return backupActuator.state().getCheckpointStates().stream()
        .mapToLong(PartitionCheckpointState::getCheckpointId)
        .max()
        .orElse(0L);
  }

  /**
   * Waits for the first marker after {@code checkpointId} that every partition has published to its
   * backup metadata and uploaded the log up to, and returns it as partition 1 took it.
   */
  static CheckpointEntry awaitUploadedMarkerAfter(
      final BackupStore store, final int partitionCount, final long checkpointId) {
    final var logView = new BackupLogView(store.objectStore());
    return await("a marker after checkpoint %d is published and uploaded".formatted(checkpointId))
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofMillis(500))
        .ignoreExceptions()
        .until(
            () -> uploadedMarkerAfter(store, logView, partitionCount, checkpointId),
            Optional::isPresent)
        .orElseThrow();
  }

  private static Optional<CheckpointEntry> uploadedMarkerAfter(
      final BackupStore store,
      final BackupLogView logView,
      final int partitionCount,
      final long checkpointId) {
    final var partitions =
        IntStream.rangeClosed(1, partitionCount).mapToObj(p -> storedMetadata(store, p)).toList();
    return partitions.getFirst().checkpoints().stream()
        .filter(checkpoint -> checkpoint.checkpointType() == CheckpointType.MARKER)
        .filter(checkpoint -> checkpoint.checkpointId() > checkpointId)
        .filter(
            marker ->
                partitions.stream()
                    .allMatch(metadata -> isUploaded(logView, metadata, marker.checkpointId())))
        .findFirst();
  }

  private static boolean isUploaded(
      final BackupLogView logView, final BackupMetadata metadata, final long markerId) {
    final var marker =
        metadata.checkpoints().stream()
            .filter(checkpoint -> checkpoint.checkpointId() == markerId)
            .findFirst();
    if (marker.isEmpty()) {
      return false;
    }
    final String clusterId = metadata.clusterId().orElseThrow();
    final String tenantId = metadata.tenantId().orElseThrow();
    final var uploaded =
        logView.latestCoveredPosition(
            new LogId(clusterId, tenantId, metadata.partitionId()),
            DeterministicHistorySupplier.historyId(clusterId, tenantId),
            0);
    return uploaded.isPresent() && uploaded.getAsLong() >= marker.get().checkpointPosition();
  }

  static BackupMetadata storedMetadata(final BackupStore store, final int partitionId) {
    try {
      return BackupMetadataSyncer.MAPPER.readValue(
          store.loadBackupMetadata(partitionId).join().orElseThrow(), BackupMetadata.class);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** The timestamp of the checkpoint as partition 1 took it. */
  static Instant checkpointTimestamp(final BackupStore store, final long checkpointId) {
    return storedMetadata(store, 1).checkpoints().stream()
        .filter(checkpoint -> checkpoint.checkpointId() == checkpointId)
        .findFirst()
        .orElseThrow()
        .checkpointTimestamp();
  }

  /**
   * Restores the time range with the standalone restore app into the broker's emptied working
   * directory, without telling it the cluster id, then starts the broker again.
   */
  static void restoreWithRestoreApp(
      final TestStandaloneBroker broker,
      final Path backupDir,
      final int partitionCount,
      final Instant from,
      final Instant to)
      throws IOException {
    broker.stop();
    FileUtil.deleteFolder(broker.getWorkingDirectory());
    FileUtil.ensureDirectoryExists(broker.getWorkingDirectory());
    try (final var restoreApp =
        new TestRestoreApp()
            .withProperty("camunda.data.secondary-storage.type", "none")
            .withUnifiedConfig(
                cfg -> {
                  cfg.getCluster().setPartitionCount(partitionCount);
                  configureBackup(cfg, backupDir);
                })
            .withWorkingDirectory(broker.getWorkingDirectory())
            .withTimeRange(from, to)) {
      restoreApp.start();
    }
    broker.start().awaitCompleteTopology(broker.unifiedConfig());
  }

  /**
   * Asserts that exactly the expected instances survive the restore, and none of the discarded ones
   * created after the restore point. Instances created on every partition after the restore are a
   * barrier: a partition only processes them once it replayed all its restored records, so once
   * their jobs are activated, the job of every restored instance was activatable too.
   */
  static void assertOnlyInstancesRestored(
      final TestStandaloneBroker broker,
      final Collection<Long> expectedInstances,
      final Collection<Long> discardedInstances) {
    try (final var client = broker.newClientBuilder().build()) {
      final var barrier =
          createInstances(client, broker.unifiedConfig().getCluster().getPartitionCount());
      final var expectedWithBarrier = new HashSet<>(expectedInstances);
      expectedWithBarrier.addAll(barrier);
      final var activatedInstances =
          InProcessRestoreTestUtil.awaitJobsOfInstancesActivatable(
              client, JOB_TYPE, expectedWithBarrier);
      assertThat(activatedInstances)
          .describedAs("no instance created after the restore point survives the restore")
          .doesNotContainAnyElementsOf(discardedInstances)
          .describedAs("only the instances up to the restore point survive the restore")
          .containsExactlyInAnyOrderElementsOf(expectedWithBarrier);
    }
  }
}
