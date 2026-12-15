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

import feign.FeignException;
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
import io.camunda.zeebe.protocol.Protocol;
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
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;

/**
 * Restores a time range up to a marker checkpoint taken after the last backup, which only the log
 * uploaded continuously past that backup holds. Shared by {@link LowRpoMarkerRestoreIT}, {@link
 * InProcessStreamingMarkerRestoreIT} and {@link MixedLayoutRestoreIT}.
 */
final class MarkerRestoreSupport {

  static final String PROCESS_ID = "process";
  static final String JOB_TYPE = "task";
  static final Duration LOG_UPLOAD_INTERVAL = Duration.ofMillis(200);
  static final Duration CHECKPOINT_INTERVAL = Duration.ofSeconds(2);
  static final String INSTANCE_TAG = "instanceTag";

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

  /**
   * Creates instances until every partition has one, each with a unique {@link #INSTANCE_TAG}, and
   * returns their tags. A restore rewinds the key generator, so an instance created after it can
   * get the key of a discarded one; only the tag tells them apart.
   */
  static List<String> createInstances(final CamundaClient client, final int partitionCount) {
    final List<String> tags = new ArrayList<>();
    final Set<Integer> partitionsWithInstance = new HashSet<>();
    await("every partition has at least one process instance with a pending job")
        .timeout(Duration.ofSeconds(60))
        // might throw an exception when a partition has not yet received deployment distribution
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var tag = UUID.randomUUID().toString();
              final var instance =
                  client
                      .newCreateInstanceCommand()
                      .bpmnProcessId(PROCESS_ID)
                      .latestVersion()
                      .variables(Map.of(INSTANCE_TAG, tag))
                      .send()
                      .join();
              tags.add(tag);
              partitionsWithInstance.add(
                  Protocol.decodePartitionId(instance.getProcessInstanceKey()));
              assertThat(partitionsWithInstance)
                  .containsExactlyInAnyOrderElementsOf(
                      IntStream.rangeClosed(1, partitionCount).boxed().toList());
            });
    return tags;
  }

  /**
   * Takes a backup and waits until it is completed and published to the backup metadata. A marker
   * the brokers take continuously can claim the checkpoint the backup is requested for, which the
   * actuator rejects as a conflict, so taking the backup is retried until it is accepted.
   */
  static long takeAndAwaitBackup(final BackupActuator backupActuator) {
    final long backupId =
        await("a backup is accepted")
            .timeout(Duration.ofSeconds(30))
            .pollInterval(Duration.ofMillis(200))
            .ignoreException(FeignException.Conflict.class)
            .until(() -> backupActuator.take().getBackupId(), Objects::nonNull);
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
    restoreWithRestoreApp(
        broker,
        partitionCount,
        cfg -> configureBackup(cfg, backupDir),
        restoreApp -> restoreApp.withTimeRange(from, to));
  }

  /**
   * Restores the backup with the standalone restore app into the broker's emptied working
   * directory, without telling it the cluster id, then starts the broker again.
   */
  static void restoreBackupWithRestoreApp(
      final TestStandaloneBroker broker,
      final Path backupDir,
      final int partitionCount,
      final long backupId)
      throws IOException {
    restoreWithRestoreApp(
        broker,
        partitionCount,
        cfg -> configureBackup(cfg, backupDir),
        restoreApp -> restoreApp.withBackupId(backupId));
  }

  /**
   * Restores what {@code restorePoint} selects with the standalone restore app into the broker's
   * emptied working directory, without telling it the cluster id, then starts the broker again.
   */
  static void restoreWithRestoreApp(
      final TestStandaloneBroker broker,
      final int partitionCount,
      final Consumer<Camunda> configureBackup,
      final UnaryOperator<TestRestoreApp> restorePoint)
      throws IOException {
    broker.stop();
    FileUtil.deleteFolder(broker.getWorkingDirectory());
    FileUtil.ensureDirectoryExists(broker.getWorkingDirectory());
    try (final var restoreApp =
        restorePoint.apply(
            new TestRestoreApp()
                .withProperty("camunda.data.secondary-storage.type", "none")
                .withUnifiedConfig(
                    cfg -> {
                      cfg.getCluster().setPartitionCount(partitionCount);
                      configureBackup.accept(cfg);
                    })
                .withWorkingDirectory(broker.getWorkingDirectory()))) {
      restoreApp.start();
    }
    broker.start().awaitCompleteTopology(broker.unifiedConfig());
  }

  /**
   * Asserts that exactly the expected instances survive the restore, and none of the discarded ones
   * created after the restore point, by their {@link #INSTANCE_TAG}s. Instances created on every
   * partition after the restore are a barrier: a partition only processes them once it replayed all
   * its restored records, so once their jobs are activated, the job of every restored instance was
   * activatable too.
   */
  static void assertOnlyInstancesRestored(
      final TestStandaloneBroker broker,
      final Collection<String> expectedInstances,
      final Collection<String> discardedInstances) {
    try (final var client = broker.newClientBuilder().build()) {
      final var barrier =
          createInstances(client, broker.unifiedConfig().getCluster().getPartitionCount());
      final var expectedWithBarrier = new HashSet<>(expectedInstances);
      expectedWithBarrier.addAll(barrier);
      final var activatedInstances = awaitJobsOfInstancesActivatable(client, expectedWithBarrier);
      assertThat(activatedInstances)
          .describedAs("no instance created after the restore point survives the restore")
          .doesNotContainAnyElementsOf(discardedInstances)
          .describedAs("only the instances up to the restore point survive the restore")
          .containsExactlyInAnyOrderElementsOf(expectedWithBarrier);
    }
  }

  /** Activates jobs until those of the given instances are, and returns every activated tag. */
  private static Set<String> awaitJobsOfInstancesActivatable(
      final CamundaClient client, final Collection<String> instanceTags) {
    final Set<String> activatedTags = new HashSet<>();
    await("the jobs of the restored instances can be activated")
        .timeout(Duration.ofSeconds(60))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              client
                  .newActivateJobsCommand()
                  .jobType(JOB_TYPE)
                  .maxJobsToActivate(1000)
                  .fetchVariables(INSTANCE_TAG)
                  .send()
                  .join()
                  .getJobs()
                  .forEach(
                      job -> activatedTags.add((String) job.getVariablesAsMap().get(INSTANCE_TAG)));
              assertThat(activatedTags).containsAll(instanceTags);
            });
    return activatedTags;
  }
}
