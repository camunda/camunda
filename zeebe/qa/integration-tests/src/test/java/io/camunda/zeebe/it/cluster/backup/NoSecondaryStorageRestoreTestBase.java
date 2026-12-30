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

import io.camunda.client.CamundaClient;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup.BackupStoreType;
import io.camunda.management.backups.CheckpointType;
import io.camunda.management.backups.PartitionBackupInfo;
import io.camunda.management.backups.PartitionCheckpointState;
import io.camunda.management.backups.StateCode;
import io.camunda.zeebe.management.cluster.ClusterConfigPatchRequest;
import io.camunda.zeebe.management.cluster.ClusterConfigPatchRequestPartitions;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.actuator.ClusterActuator;
import io.camunda.zeebe.qa.util.actuator.PartitionsActuator;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.qa.util.topology.ClusterActuatorAssert;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.stream.Collectors;
import org.apache.commons.lang3.RandomStringUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

/**
 * Shared fixture and test cases for restoring without a secondary storage. Without exported
 * positions to keep consistent with, the restore point is resolved from the backups alone, over the
 * partitions of the last backup to restore.
 *
 * <p>Every test case here is exercised by two concrete subclasses, one per restore execution path:
 * {@link NoSecondaryStorageRestoreIT} (a separate, standalone restore application) and {@link
 * InProcessNoSecondaryStorageRestoreIT} (triggered over a running broker's REST endpoint while it
 * is in {@code RECOVERING} mode). Both resolve the request with the same validation, so they must
 * restore, and reject, the same requests.
 *
 * <p>Uses a filesystem backup store, so no containers are needed.
 */
@ZeebeIntegration
abstract class NoSecondaryStorageRestoreTestBase implements ClockSupport {

  protected static final int PARTITION_COUNT = 2;
  private static final int SCALED_PARTITION_COUNT = PARTITION_COUNT + 1;
  private static final String PROCESS_ID = "process";
  private static final String JOB_TYPE = "task";
  private static final Duration MARKER_INTERVAL = Duration.ofHours(1);

  @TestZeebe(partitionCount = PARTITION_COUNT)
  protected final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withSecondaryStorageType(SecondaryStorageType.none)
          .withUnifiedConfig(this::configureBroker);

  /**
   * The partition count the restore is configured with, which a scale up raises above the backups'
   * partitions.
   */
  protected int configuredPartitionCount = PARTITION_COUNT;

  private BackupActuator backupActuator;

  @BeforeEach
  void setUpBase() {
    backupActuator = BackupActuator.of(broker);
    pinClock(broker);
  }

  @Test
  void shouldRestoreFromATimeRange() throws Exception {
    // given - instances backed up before and within the time range, and some after it
    final List<Long> createdUntilTo = new ArrayList<>();
    final Instant from;
    final Instant to;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createdUntilTo.addAll(createInstances(client));
      takeAndAwaitBackup();
      from = currentTime(broker);

      createdUntilTo.addAll(createInstances(client));
      takeAndAwaitBackup();
      createdUntilTo.addAll(createInstances(client));
      takeAndAwaitBackup();
      to = currentTime(broker);

      createInstances(client);
      takeAndAwaitBackup();
    }

    // when
    restore(RestoreRequest.timeRange(from, to));

    // then - every partition ends at the backup closest to `to`
    assertOnlyInstancesRestored(createdUntilTo);
  }

  @Test
  void shouldRestoreTheLatestCheckpointWhenOnlyFromIsGiven() throws Exception {
    // given
    final List<Long> backedUp = new ArrayList<>();
    final Instant from;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      backedUp.addAll(createInstances(client));
      takeAndAwaitBackup();
      from = currentTime(broker);

      backedUp.addAll(createInstances(client));
      takeAndAwaitBackup();

      createInstances(client);
    }

    // when
    restore(RestoreRequest.timeRange(from, null));

    // then - every partition ends at the latest backup, without what was created after it
    assertOnlyInstancesRestored(backedUp);
  }

  @Test
  void shouldRestoreToAMarkerCheckpoint() throws Exception {
    // given - instances created before and after a marker; the next backup holds both
    final List<Long> createdBeforeMarker = new ArrayList<>();
    final Instant from;
    final Instant markerTimestamp;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createdBeforeMarker.addAll(createInstances(client));
      takeAndAwaitBackup();
      from = currentTime(broker);

      createdBeforeMarker.addAll(createInstances(client));
      markerTimestamp = awaitMarker();
      createInstances(client);
      takeAndAwaitBackup();
    }

    // when
    restore(RestoreRequest.timeRange(from, markerTimestamp));

    // then - every partition ends at the marker
    assertOnlyInstancesRestored(createdBeforeMarker);
  }

  @Test
  void shouldRestoreFromMultipleBackups() throws Exception {
    // given
    final List<Long> backedUp = new ArrayList<>();
    final long firstBackup;
    final long secondBackup;
    final long thirdBackup;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      backedUp.addAll(createInstances(client));
      firstBackup = takeAndAwaitBackup();
      backedUp.addAll(createInstances(client));
      secondBackup = takeAndAwaitBackup();
      backedUp.addAll(createInstances(client));
      thirdBackup = takeAndAwaitBackup();
      createInstances(client);
    }

    // when
    restore(RestoreRequest.backups(firstBackup, secondBackup, thirdBackup));

    // then - every partition ends at the last backup, without what was created after it
    assertOnlyInstancesRestored(backedUp);
  }

  @Test
  void shouldNotRestoreOverAGapBetweenBackups() throws Exception {
    // given - three backups spanning multiple segments, with snapshots compacting the log between
    final long firstBackup;
    final long lastBackup;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createLargeInstances(client);
      firstBackup = takeAndAwaitBackup();

      PartitionsActuator.of(broker).takeSnapshot();
      createLargeInstances(client);
      takeAndAwaitBackup();

      lastBackup = awaitBackupWithLogStartingAfter(firstBackup);
    }

    // when / then - skipping the backups in between leaves a gap in the restored log
    assertRestoreNotApplied(
        RestoreRequest.backups(firstBackup, lastBackup),
        "Cannot find a record at checkpoint position");
  }

  @Test
  void shouldRejectRestoreWithoutArguments() throws Exception {
    // given
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createInstances(client);
      takeAndAwaitBackup();
    }

    // when / then - without exported positions, there is no latest checkpoint to restore
    assertRestoreRejected(
        RestoreRequest.latest(),
        IllegalArgumentException.class,
        "no backupId was specified and no exported-position data is available");
  }

  @Test
  void shouldRejectTimeRangeWithoutFrom() throws Exception {
    // given
    final Instant to;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createInstances(client);
      takeAndAwaitBackup();
      to = currentTime(broker);
    }

    // when / then - without exported positions, only `from` picks the range to restore from
    assertRestoreRejected(
        RestoreRequest.timeRange(null, to),
        IllegalArgumentException.class,
        "from is required for a time range restore when no exported-position data is available");
  }

  @Test
  void shouldRejectTimeRangeStartingBeforeTheBackups() throws Exception {
    // given
    final Instant beforeTheBackups = currentTime(broker).minus(MARKER_INTERVAL);
    final Instant to;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createInstances(client);
      takeAndAwaitBackup();
      to = currentTime(broker);
    }

    // when / then - no range of backups starts at or before `from`
    assertRestoreRejected(
        RestoreRequest.timeRange(beforeTheBackups, to),
        IllegalStateException.class,
        "No usable range found");
  }

  @Test
  void shouldRestoreFromTheRangeOfBackupsThatContainsFrom() throws Exception {
    // given - two ranges of backups, split by deleting the backup between them. Both start
    // before `from`, but only the second one reaches it
    final List<Long> createdUntilTo = new ArrayList<>();
    final Instant from;
    final Instant to;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createdUntilTo.addAll(createInstances(client));
      final long firstBackup = takeAndAwaitBackup();
      createdUntilTo.addAll(createInstances(client));
      final long deletedBackup = takeAndAwaitBackup();
      createdUntilTo.addAll(createInstances(client));
      final long thirdBackup = takeAndAwaitBackup();
      from = currentTime(broker);

      createdUntilTo.addAll(createInstances(client));
      takeAndAwaitBackup();
      to = currentTime(broker);
      createInstances(client);

      InProcessRestoreTestUtil.deleteBackupSplittingItsRange(
          backupActuator, PARTITION_COUNT, firstBackup, deletedBackup, thirdBackup);
    }

    // when
    restore(RestoreRequest.timeRange(from, to));

    // then - every partition ends at the backup closest to `to` in the second range, not at the
    // end of the first one
    assertOnlyInstancesRestored(createdUntilTo);
  }

  @Test
  void shouldRestoreFromABackup() throws Exception {
    // given
    final List<Long> backedUp;
    final long backupId;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      backedUp = createInstances(client);
      backupId = takeAndAwaitBackup();
      createInstances(client);
    }

    // when
    restore(RestoreRequest.backups(backupId));

    // then - every partition ends at the backup, without what was created after it
    assertOnlyInstancesRestored(backedUp);
  }

  @Test
  void shouldRejectANonExistingBackup() throws Exception {
    // given
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createInstances(client);
      takeAndAwaitBackup();
    }

    // when / then
    assertRestoreRejected(
        RestoreRequest.backups(1234L),
        NoSuchElementException.class,
        "No completed backup found with backup id 1234");
  }

  @Test
  void shouldRejectABackupTogetherWithATimeRange() throws Exception {
    // given
    final long backupId;
    final Instant from;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      from = currentTime(broker);
      createInstances(client);
      backupId = takeAndAwaitBackup();
    }

    // when / then - the restore app rejects it while parsing its arguments, in its own words
    assertRestoreRejected(
        new RestoreRequest(List.of(backupId), from, null), IllegalArgumentException.class, "both");
  }

  @Test
  void shouldRejectATimeRangeEndingBeforeItStarts() throws Exception {
    // given
    final Instant from;
    final Instant to;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createInstances(client);
      to = currentTime(broker);
      takeAndAwaitBackup();
      from = currentTime(broker);
    }

    // when / then
    assertRestoreRejected(
        RestoreRequest.timeRange(from, to),
        IllegalArgumentException.class,
        "Invalid time range: from");
  }

  @Test
  void shouldRestoreTheBackupsPartitionsOfABackupAfterAScaleUp() throws Exception {
    // given - a backup of the 2 partitions
    final List<Long> backedUp;
    final long backupId;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      backedUp = createInstances(client);
      backupId = takeAndAwaitBackup();
    }

    // and - the cluster is scaled up to 3 partitions, with a later backup holding all 3
    final var clusterActuator = ClusterActuator.of(broker);
    scaleUp(clusterActuator, SCALED_PARTITION_COUNT);
    try (final var client = broker.newClientBuilder().build()) {
      InProcessRestoreTestUtil.createInstancesOnEveryPartition(
          client, PROCESS_ID, SCALED_PARTITION_COUNT);
    }
    takeAndAwaitBackup();

    // when
    configuredPartitionCount = SCALED_PARTITION_COUNT;
    restore(RestoreRequest.backups(backupId));

    // then - only the backup's partitions are restored, and the group routes over them again
    assertOnlyInstancesRestored(backedUp);
    assertRestoredOnlyThePartitionsBeforeTheScaleUp();
  }

  @Test
  void shouldRestoreTheBackupsPartitionsOfATimeRangeAfterAScaleUp() throws Exception {
    // given - backups of the 2 partitions within the time range
    final List<Long> createdUntilTo = new ArrayList<>();
    final Instant from;
    final Instant to;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createdUntilTo.addAll(createInstances(client));
      takeAndAwaitBackup();
      from = currentTime(broker);

      createdUntilTo.addAll(createInstances(client));
      takeAndAwaitBackup();
      to = currentTime(broker);
    }

    // and - the cluster is scaled up to 3 partitions, with a later backup holding all 3
    final var clusterActuator = ClusterActuator.of(broker);
    scaleUp(clusterActuator, SCALED_PARTITION_COUNT);
    // messages keep being correlated over the partitions from before the scale up
    InProcessRestoreTestUtil.assertRoutesOverPartitions(
        clusterActuator, SCALED_PARTITION_COUNT, PARTITION_COUNT);
    try (final var client = broker.newClientBuilder().build()) {
      InProcessRestoreTestUtil.createInstancesOnEveryPartition(
          client, PROCESS_ID, SCALED_PARTITION_COUNT);
    }
    takeAndAwaitBackup();

    // when - the time range ends before the scale up, so its last backup holds only 2 partitions
    configuredPartitionCount = SCALED_PARTITION_COUNT;
    restore(RestoreRequest.timeRange(from, to));

    // then - only the backup's partitions are restored, up to `to`
    assertOnlyInstancesRestored(createdUntilTo);
    assertRestoredOnlyThePartitionsBeforeTheScaleUp();
  }

  @Test
  void shouldRestoreEveryPartitionOfABackupTakenAfterAScaleUp() throws Exception {
    // given - a backup taken after the cluster was scaled up from 2 to 3 partitions
    final List<Long> backedUp = new ArrayList<>();
    final long backupId;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      backedUp.addAll(createInstances(client));
    }
    scaleUp(ClusterActuator.of(broker), SCALED_PARTITION_COUNT);
    try (final var client = broker.newClientBuilder().build()) {
      backedUp.addAll(
          InProcessRestoreTestUtil.createInstancesOnEveryPartition(
              client, PROCESS_ID, SCALED_PARTITION_COUNT));
    }
    backupId = takeAndAwaitBackup();

    // when
    configuredPartitionCount = SCALED_PARTITION_COUNT;
    restore(RestoreRequest.backups(backupId));

    // then - all 3 partitions are restored, with the data from before and after the scale up
    assertOnlyInstancesRestored(backedUp);
    assertRestoredEveryPartitionAfterAScaleUp();
  }

  @Test
  void shouldRestoreEveryPartitionOfATimeRangeAfterAScaleUp() throws Exception {
    // given - a time range whose backups were all taken after the cluster was scaled up
    final List<Long> backedUp = new ArrayList<>();
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      backedUp.addAll(createInstances(client));
    }
    scaleUp(ClusterActuator.of(broker), SCALED_PARTITION_COUNT);
    final Instant from;
    final Instant to;
    try (final var client = broker.newClientBuilder().build()) {
      backedUp.addAll(
          InProcessRestoreTestUtil.createInstancesOnEveryPartition(
              client, PROCESS_ID, SCALED_PARTITION_COUNT));
      takeAndAwaitBackup();
      from = currentTime(broker);

      backedUp.addAll(
          InProcessRestoreTestUtil.createInstancesOnEveryPartition(
              client, PROCESS_ID, SCALED_PARTITION_COUNT));
      takeAndAwaitBackup();
      to = currentTime(broker);

      InProcessRestoreTestUtil.createInstancesOnEveryPartition(
          client, PROCESS_ID, SCALED_PARTITION_COUNT);
      takeAndAwaitBackup();
    }

    // when
    configuredPartitionCount = SCALED_PARTITION_COUNT;
    restore(RestoreRequest.timeRange(from, to));

    // then - all 3 partitions are restored up to `to`
    assertOnlyInstancesRestored(backedUp);
    assertRestoredEveryPartitionAfterAScaleUp();
  }

  @Test
  void shouldRejectATimeRangeSpanningAScaleUp() throws Exception {
    // given - a time range starting at a backup of the 2 partitions, and ending at a backup taken
    // after the cluster was scaled up to 3. A range of
    // backups starts at its first backup, so `from` is its timestamp
    final Instant from;
    final long lastBackup;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createInstances(client);
      from = checkpointTimestamp(takeAndAwaitBackup());
    }
    scaleUp(ClusterActuator.of(broker), SCALED_PARTITION_COUNT);
    final Instant to;
    try (final var client = broker.newClientBuilder().build()) {
      InProcessRestoreTestUtil.createInstancesOnEveryPartition(
          client, PROCESS_ID, SCALED_PARTITION_COUNT);
      lastBackup = takeAndAwaitBackup();
      to = currentTime(broker);
    }

    // when / then - the backups of the range do not hold the same partitions
    configuredPartitionCount = SCALED_PARTITION_COUNT;
    assertRestoreRejected(
        RestoreRequest.timeRange(from, to),
        IllegalStateException.class,
        "Cannot restore: backup %d was taken with %d partitions, but %d partitions are expected"
            .formatted(lastBackup, SCALED_PARTITION_COUNT, PARTITION_COUNT));
  }

  @Test
  void shouldRestoreAMarkerBeforeAScaleUpAndScaleUpAgain() throws Exception {
    // given - a marker taken with the 2 partitions
    final List<Long> createdBeforeMarker = new ArrayList<>();
    final Instant from;
    final Instant markerTimestamp;
    try (final var client = broker.newClientBuilder().build()) {
      deployTestProcess(client);
      createdBeforeMarker.addAll(createInstances(client));
      takeAndAwaitBackup();
      from = currentTime(broker);

      createdBeforeMarker.addAll(createInstances(client));
      markerTimestamp = awaitMarker();
      createInstances(client);
    }

    // and - the cluster is scaled up to 3 partitions, and the backup that holds the log up to the
    // marker is only taken after that, so it records 3 partitions
    scaleUp(ClusterActuator.of(broker), SCALED_PARTITION_COUNT);
    try (final var client = broker.newClientBuilder().build()) {
      InProcessRestoreTestUtil.createInstancesOnEveryPartition(
          client, PROCESS_ID, SCALED_PARTITION_COUNT);
    }
    takeAndAwaitBackup();

    // when - restoring the marker scales the cluster back down to the partitions it was taken with
    configuredPartitionCount = SCALED_PARTITION_COUNT;
    restore(RestoreRequest.timeRange(from, markerTimestamp));

    // then - the 2 partitions end at the marker, and partition 3 is dropped
    assertOnlyInstancesRestored(createdBeforeMarker);
    assertRestoredOnlyThePartitionsBeforeTheScaleUp();

    // when - the restored cluster is scaled up again
    scaleUp(ClusterActuator.of(broker), SCALED_PARTITION_COUNT);

    // then - the partition the restore dropped is added back, and processes again
    assertRestoredEveryPartitionAfterAScaleUp();
  }

  /**
   * Asserts that only the partitions from before the scale up are restored, and that the group
   * routes over them again. After the standalone restore the broker takes the routing state from
   * the restored data once it is up, so the routing settles shortly after.
   */
  private void assertRestoredOnlyThePartitionsBeforeTheScaleUp() {
    InProcessRestoreTestUtil.assertOnlyRestoredPartitionDirectories(
        broker.getWorkingDirectory(),
        DEFAULT_PHYSICAL_TENANT_ID,
        PARTITION_COUNT,
        SCALED_PARTITION_COUNT);
    final var restoredClusterActuator = ClusterActuator.of(broker);
    await("the group routes over the restored partitions")
        .timeout(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                InProcessRestoreTestUtil.assertRoutesOverPartitions(
                    restoredClusterActuator, PARTITION_COUNT));
    InProcessRestoreTestUtil.assertNewInstancesLandOnPartitions(
        broker, PROCESS_ID, PARTITION_COUNT);
  }

  private void assertRestoredEveryPartitionAfterAScaleUp() {
    InProcessRestoreTestUtil.assertOnlyRestoredPartitionDirectories(
        broker.getWorkingDirectory(),
        DEFAULT_PHYSICAL_TENANT_ID,
        SCALED_PARTITION_COUNT,
        SCALED_PARTITION_COUNT);
    final var clusterActuator = ClusterActuator.of(broker);
    await("the group routes over the scaled up partitions")
        .timeout(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                InProcessRestoreTestUtil.assertRoutesOverPartitions(
                    clusterActuator, SCALED_PARTITION_COUNT, PARTITION_COUNT));
    InProcessRestoreTestUtil.assertNewInstancesLandOnPartitions(
        broker, PROCESS_ID, SCALED_PARTITION_COUNT);
  }

  /**
   * Restores as requested and leaves the broker running and ready for verification (e.g. by
   * restarting it, for the standalone path, or by completing an in-process restore change plan and
   * waiting for the broker to return to {@code ACTIVE}).
   */
  abstract void restore(RestoreRequest request) throws Exception;

  /**
   * Asserts that the request is rejected before anything is restored, by the validation both paths
   * share, with the given exception.
   */
  abstract void assertRestoreRejected(
      RestoreRequest request, Class<? extends RuntimeException> expectedType, String message)
      throws Exception;

  /**
   * Asserts that the request passes validation but the resolved backups cannot be restored. The
   * standalone path fails with the given message; the in-process path keeps retrying, so its
   * partitions never leave {@code RESTORING}.
   */
  abstract void assertRestoreNotApplied(RestoreRequest request, String message) throws Exception;

  /**
   * The backup store's base directory. Declared as a {@code static @TempDir} field on each concrete
   * subclass so JUnit injects it before that subclass's {@code broker} field initializer runs
   * {@link #configureBroker}.
   */
  protected abstract Path backupDir();

  protected void configureBackupStore(final Camunda cfg) {
    final var backup = cfg.getData().getPrimaryStorage().getBackup();
    backup.setStore(BackupStoreType.FILESYSTEM);
    backup.getFilesystem().setBasePath(backupDir().toAbsolutePath().toString());
    backup.setContinuous(true);
  }

  /**
   * Scales the cluster up. The broker's clock is pinned, so the configuration change only makes
   * progress, e.g. through a retry backoff, when the clock is moved on, which every poll here does.
   */
  private void scaleUp(final ClusterActuator clusterActuator, final int partitionCount) {
    final var scaleUp =
        clusterActuator.patchCluster(
            new ClusterConfigPatchRequest()
                .partitions(
                    new ClusterConfigPatchRequestPartitions()
                        .count(partitionCount)
                        .replicationFactor(1)),
            false,
            false);
    await("cluster is scaled up to %d partitions".formatted(partitionCount))
        .timeout(Duration.ofSeconds(90))
        .untilAsserted(
            () -> {
              progressClock(broker, 1000);
              ClusterActuatorAssert.assertThat(clusterActuator)
                  .hasCompletedChanges(scaleUp.getChangeId())
                  .doesNotHavePendingChanges();
            });
  }

  private void assertOnlyInstancesRestored(final List<Long> expectedInstances) {
    try (final var client = broker.newClientBuilder().build()) {
      final var activatedInstances =
          InProcessRestoreTestUtil.awaitJobsOfInstancesActivatable(
              client, JOB_TYPE, expectedInstances);
      assertThat(activatedInstances)
          .describedAs("only the instances up to the restore point survive the restore")
          .containsExactlyInAnyOrderElementsOf(expectedInstances);
    }
  }

  private List<Long> createInstances(final CamundaClient client) {
    return InProcessRestoreTestUtil.createInstancesOnEveryPartition(
        client, PROCESS_ID, PARTITION_COUNT);
  }

  /** Creates enough data to span multiple log segments, so a snapshot can compact some away. */
  /**
   * Takes snapshots and backups until one backup's log starts after the given backup's checkpoint
   * on every partition, so restoring both leaves a gap between them.
   *
   * <p>Taking a snapshot only triggers it, and with continuous backups its position is capped at
   * the latest backup position the engine has seen, which can still be the earlier backup's. Until
   * a snapshot past that checkpoint compacts the log, a new backup still contains the checkpoint.
   */
  private long awaitBackupWithLogStartingAfter(final long earlierId) {
    final Map<Integer, Long> checkpointPositions =
        backupActuator.status(earlierId).getDetails().stream()
            .collect(
                Collectors.toMap(
                    PartitionBackupInfo::getPartitionId,
                    PartitionBackupInfo::getCheckpointPosition));
    return await("a backup whose log starts after backup %d".formatted(earlierId))
        .pollInterval(Duration.ofSeconds(1))
        .atMost(Duration.ofMinutes(2))
        .until(
            () -> {
              PartitionsActuator.of(broker).takeSnapshot();
              return takeAndAwaitBackup();
            },
            backupId ->
                backupActuator.status(backupId).getDetails().stream()
                    .allMatch(
                        details ->
                            details.getFirstLogPosition() != null
                                && details.getFirstLogPosition()
                                    > checkpointPositions.get(details.getPartitionId())));
  }

  private static void createLargeInstances(final CamundaClient client) {
    for (int i = 0; i < 100; i++) {
      client
          .newCreateInstanceCommand()
          .bpmnProcessId(PROCESS_ID)
          .latestVersion()
          .variables(Map.of("test", RandomStringUtils.insecure().nextAlphabetic(100_000)))
          .send()
          .join();
    }
  }

  /**
   * The timestamp of the checkpoint the backup was taken at, on the partition that took it last. A
   * range of backups starts at its first backup, so a time range that is to start there has to
   * start at that exact timestamp: the checkpoint's id is not it.
   */
  private Instant checkpointTimestamp(final long checkpointId) {
    return backupActuator.state().getCheckpointStates().stream()
        .filter(state -> state.getCheckpointId() == checkpointId)
        .map(state -> state.getCheckpointTimestamp().toInstant())
        .max(Comparator.naturalOrder())
        .orElseThrow();
  }

  private long takeAndAwaitBackup() {
    progressClock(broker, 2000);
    final long backupId = Optional.ofNullable(backupActuator.take().getBackupId()).orElseThrow();
    await("backup is completed")
        .timeout(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(backupActuator.status(backupId).getState())
                    .isEqualTo(StateCode.COMPLETED));
    InProcessRestoreTestUtil.awaitBackupInMetadata(backupActuator, backupId);
    return backupId;
  }

  /**
   * Moves the pinned clock past the marker interval, so the checkpoint scheduler takes a marker
   * checkpoint, and returns the marker's timestamp once every partition has it.
   */
  private Instant awaitMarker() {
    final var previousCheckpointId =
        backupActuator.state().getCheckpointStates().stream()
            .mapToLong(PartitionCheckpointState::getCheckpointId)
            .max()
            .orElseThrow();
    progressClock(broker, MARKER_INTERVAL.plusSeconds(1).toMillis());
    final var markers =
        await("a marker checkpoint is taken on every partition")
            .atMost(Duration.ofSeconds(30))
            .ignoreExceptions()
            .until(
                () -> backupActuator.state().getCheckpointStates(),
                states ->
                    states.size() == PARTITION_COUNT
                        && states.stream()
                            .allMatch(
                                state ->
                                    state.getCheckpointType() == CheckpointType.MARKER
                                        && state.getCheckpointId() > previousCheckpointId));
    return markers.getFirst().getCheckpointTimestamp().toInstant();
  }

  private static void deployTestProcess(final CamundaClient client) {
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

  private void configureBroker(final Camunda cfg) {
    cfg.getSystem().setClockControlled(true);
    cfg.getCluster().setPartitionCount(PARTITION_COUNT);
    configureBackupStore(cfg);
    // A marker is taken at startup, as no checkpoint exists yet, and then an interval after the
    // latest checkpoint, which only a test moving the pinned clock by the interval reaches
    cfg.getData().getPrimaryStorage().getBackup().setCheckpointInterval(MARKER_INTERVAL);
    // Smaller log segments for faster checkpoint creation; the max message size must fit in one
    cfg.getData().getPrimaryStorage().getLogStream().setLogSegmentSize(DataSize.ofMegabytes(1));
    cfg.getCluster().getNetwork().setMaxMessageSize(DataSize.ofKilobytes(500));
  }

  /**
   * What a restore is asked for: either the backups to restore from, or a time range whose bounds
   * may each be left out.
   */
  protected record RestoreRequest(List<Long> backupIds, Instant from, Instant to) {

    static RestoreRequest latest() {
      return new RestoreRequest(List.of(), null, null);
    }

    static RestoreRequest timeRange(final Instant from, final Instant to) {
      return new RestoreRequest(List.of(), from, to);
    }

    static RestoreRequest backups(final Long... backupIds) {
      return new RestoreRequest(List.of(backupIds), null, null);
    }
  }
}
