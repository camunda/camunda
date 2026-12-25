/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import feign.FeignException;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup.BackupStoreType;
import io.camunda.management.backups.BackupInfo;
import io.camunda.management.backups.StateCode;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.actuator.ActorClockActuator;
import io.camunda.zeebe.qa.util.actuator.ActorClockActuator.AddTimeRequest;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.actuator.PartitionsActuator;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Verifies that a broker configured with a document-based secondary storage (Elasticsearch) can
 * start with {@code continuous: true}, {@code required: true}, and {@code retention} enabled but no
 * backup schedule, holds compaction until a backup is taken, accepts caller-chosen backup IDs
 * (rejecting omitted IDs), and lets retention clean up expired backups.
 *
 * <p>Log uploads stay disabled: an upload would advance UploadProgress and let compaction pass
 * index 0 before the first backup. That ES/OS accept {@code log-upload-interval} is covered by
 * PrimaryStorageBackupPropertiesTest, and log uploads on a broker by ContinuousLogUploadIT.
 */
@ZeebeIntegration
final class DocumentStoreContinuousBackupIT {

  @TempDir private static Path backupDir;

  @TestZeebe
  private final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withSecondaryStorageType(SecondaryStorageType.elasticsearch)
          .withUnifiedConfig(this::configureBroker);

  private BackupActuator backupActuator;
  private PartitionsActuator partitionsActuator;

  @BeforeEach
  void setUp() {
    backupActuator = BackupActuator.of(broker);
    partitionsActuator = PartitionsActuator.of(broker);
  }

  @Test
  void shouldSupportContinuousBackupsWithCallerChosenIdsAndRetentionOnElasticsearch() {
    // given - some processed records on partition 1
    processSomeData();

    // when - requesting a snapshot before any backup is taken
    final long processedPosition = partitionsActuator.query().get(1).processedPosition();
    partitionsActuator.takeSnapshot();

    // then - compaction is held at index 0 because continuous backups are enabled
    final var snapshotBeforeBackup = awaitSnapshotCovering(processedPosition);
    assertThat(snapshotBeforeBackup.getIndex())
        .describedAs("snapshot index before first backup")
        .isZero();

    // and - omitting backup ID is rejected because Elasticsearch keeps caller-chosen IDs
    assertThatThrownBy(() -> backupActuator.take())
        .isInstanceOf(FeignException.BadRequest.class)
        .hasMessageContaining("backupId must be provided");

    // when - taking a backup with a caller-chosen backup ID
    final long firstBackupId = 42L;
    takeAndAwaitBackup(firstBackupId);

    // then - compaction can now progress to the backed-up position
    partitionsActuator.takeSnapshot();
    await("snapshot progresses after caller-chosen backup completes")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(() -> assertThat(currentSnapshotId().getIndex()).isGreaterThan(0));

    // and - retention cleans up expired backups once a newer backup advances the retention anchor
    final long secondBackupId = 43L;
    ActorClockActuator.of(broker).addTime(new AddTimeRequest(Duration.ofSeconds(5).toMillis()));
    takeAndAwaitBackup(secondBackupId);

    await("retention deletes expired backup while keeping newer backup")
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(
            () ->
                assertThat(backupActuator.list())
                    .extracting(BackupInfo::getBackupId)
                    .doesNotContain(firstBackupId)
                    .contains(secondBackupId));
  }

  private void configureBroker(final Camunda cfg) {
    // Avoid requiring a live Elasticsearch node in this broker-level IT; secondary-storage type
    // remains elasticsearch so all backup validation and backup-ID mode checks exercise the ES
    // path.
    cfg.getSystem().setClockControlled(true);
    cfg.getData().getSecondaryStorage().setAutoconfigureCamundaExporter(false);

    final var backup = cfg.getData().getPrimaryStorage().getBackup();
    backup.setStore(BackupStoreType.FILESYSTEM);
    backup.getFilesystem().setBasePath(backupDir.toAbsolutePath().toString());
    backup.setContinuous(true);
    backup.setRequired(true);
    backup.getRetention().setWindow(Duration.ofSeconds(1));
    backup.getRetention().setCleanupSchedule("PT2S");
  }

  private void takeAndAwaitBackup(final long backupId) {
    final var response = backupActuator.take(backupId);
    assertThat(response.getMessage())
        .contains("backup with id " + backupId + " has been scheduled");
    await("backup %d completed".formatted(backupId))
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(backupActuator.status(backupId).getState())
                    .isEqualTo(StateCode.COMPLETED));
  }

  private void processSomeData() {
    try (final var client = broker.newClientBuilder().build()) {
      final var model =
          Bpmn.createExecutableProcess("process")
              .startEvent()
              .serviceTask("task", t -> t.zeebeJobType("task"))
              .endEvent()
              .done();
      final var deployment =
          client.newDeployResourceCommand().addProcessModel(model, "process.bpmn").send().join();
      final var processKey = deployment.getProcesses().getFirst().getProcessDefinitionKey();
      client.newCreateInstanceCommand().processDefinitionKey(processKey).send().join();
    }
  }

  /**
   * Waits for a persisted snapshot that includes the given processed position, so that assertions
   * on its index cannot pass before the requested snapshot exists.
   */
  private FileBasedSnapshotId awaitSnapshotCovering(final long processedPosition) {
    return await("snapshot covering processed position %d".formatted(processedPosition))
        .atMost(Duration.ofSeconds(30))
        .until(
            this::currentSnapshotIdOrNull,
            snapshotId ->
                snapshotId != null && snapshotId.getProcessedPosition() >= processedPosition);
  }

  private FileBasedSnapshotId currentSnapshotId() {
    final var snapshotId = currentSnapshotIdOrNull();
    assertThat(snapshotId).describedAs("persisted snapshot").isNotNull();
    return snapshotId;
  }

  private FileBasedSnapshotId currentSnapshotIdOrNull() {
    final var snapshotId = partitionsActuator.query().get(1).snapshotId();
    return snapshotId == null ? null : FileBasedSnapshotId.ofFileName(snapshotId).getOrThrow();
  }
}
