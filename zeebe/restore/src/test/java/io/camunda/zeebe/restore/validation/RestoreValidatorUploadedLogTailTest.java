/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore.validation;

import static io.camunda.zeebe.backup.management.BackupMetadataSyncer.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentLevel;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreParameters;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreRequest;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreResolvedRequest;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.TenantRestoreArguments;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.restore.RestoreFailure;
import io.camunda.zeebe.restore.RestoreFailure.Reason;
import io.camunda.zeebe.restore.TestRaftEntries;
import io.camunda.zeebe.util.Either;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.LongStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Verifies how {@link RestoreValidator} reads the log uploaded past each partition's last backup,
 * so that a time range can be restored to a marker taken after that backup. It finds the log from
 * the backup metadata and the backup alone, as a standalone restore does without any cluster
 * configuration.
 */
final class RestoreValidatorUploadedLogTailTest {

  private static final String CLUSTER_ID = "cluster";
  private static final String TENANT_ID = "tenant";
  private static final UUID HISTORY_ID = UUID.fromString("01960000-0000-7000-8000-000000000001");
  private static final Instant BACKUP_TIME = Instant.parse("2026-01-01T10:00:00Z");
  private static final Instant MARKER_TIME = Instant.parse("2026-01-01T10:05:00Z");
  private static final long BACKUP_ID = 1;
  private static final long BACKUP_POSITION = 100;
  private static final long MARKER_ID = 2;
  private static final long MARKER_POSITION = 150;
  private static final Instant LATER_BACKUP_TIME = Instant.parse("2026-01-01T11:00:00Z");
  private static final long LATER_BACKUP_ID = 3;
  private static final long LATER_BACKUP_POSITION = 300;

  private final BackupStore backupStore = mock(BackupStore.class);
  private final InMemoryObjectStore objectStore = new InMemoryObjectStore();
  // the statuses of each backup on the partitions stubbed so far, as listed for every partition
  private final Map<Long, List<BackupStatus>> statusesByBackup = new HashMap<>();

  @BeforeEach
  void setUp() {
    when(backupStore.objectStore()).thenReturn(objectStore);
    // no partitions beyond those a test stubs
    when(backupStore.loadBackupMetadata(anyInt()))
        .thenReturn(CompletableFuture.completedFuture(Optional.empty()));
  }

  @Test
  void shouldRestoreToAMarkerAfterTheLastBackupWithoutAConfiguredCluster() throws IOException {
    // given - the validator knows neither the cluster nor the tenant
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION + 10);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldReadTheFirstPartitionsMetadataAndLogOnce() throws IOException {
    // given
    stubPartition(1, metadata(1, 2, Optional.of(CLUSTER_ID)), streamingBackup(2));
    stubPartition(2, metadata(2, 2, Optional.of(CLUSTER_ID)), streamingBackup(2));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    uploadLog(2, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(2, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 2);
    verify(backupStore, times(1)).loadBackupMetadata(1);
    verify(backupStore, times(1)).list(rangeEndWildcard(1));
    verify(backupStore, times(1)).list(rangeEndWildcard(2));
  }

  @Test
  void shouldRestoreToAMarkerOfTheRdbmsExportedPastTheLastBackup() throws IOException {
    // given
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, partition -> BACKUP_POSITION + 20);

    // when
    final var result =
        validator.validate(
            new RestoreRequest(
                "default",
                new TenantRestoreArguments(
                    new RestoreParameters(List.of(), null, null), "rdbms", true),
                false));

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldRestoreToAMarkerAfterALegacyBackupFromTheLogUploadedAfterIt() throws IOException {
    // given - the backup names no log; the partition uploads its log into the derived history
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), legacyBackup());
    uploadLog(1, DeterministicHistorySupplier.historyId(CLUSTER_ID, TENANT_ID), MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldReportALogUploadedAfterALegacyBackupWithoutAHistoryManifestAsInconsistent()
      throws IOException {
    // given - the log was uploaded past the backup's checkpoint, but its history manifest is gone
    final var historyId = DeterministicHistorySupplier.historyId(CLUSTER_ID, TENANT_ID);
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), legacyBackup());
    uploadLog(1, historyId, MARKER_POSITION);
    objectStore.delete(new LogId(CLUSTER_ID, TENANT_ID, 1).historyManifestKey(historyId));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - the restore could not follow the log's lineage after wiping the partition
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft())
        .isInstanceOfSatisfying(
            RestoreFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo(Reason.BACKUPS_INCONSISTENT))
        .hasStackTraceContaining("Cannot resolve the lineage of history " + historyId);
  }

  @Test
  void shouldRestoreToTheLegacyBackupWhenNoLogWasUploadedAfterIt() {
    // given
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), legacyBackup());
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - the marker is not restorable, so the closest restorable checkpoint is the backup
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldRestoreToTheLastBackupWhenTheMarkerIsNotUploadedYet() throws IOException {
    // given
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION - 1);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldNotRestoreToAMarkerPastEntriesMissingFromTheUploadedLog() throws IOException {
    // given - the log after the backup's checkpoint misses the entries before the marker's object
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, 1, BACKUP_POSITION);
    uploadLog(1, HISTORY_ID, BACKUP_POSITION + 21, MARKER_POSITION + 10);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - streaming would only find the gap after the restore wiped the partition
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldNotRestoreToAMarkerPastRecordPositionsMissingFromTheUploadedLog() throws IOException {
    // given - the log holds every entry, but the entries after the backup's checkpoint hold the
    // records from position 111 on, so positions 101 to 110 are missing
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadEntries(1, HISTORY_ID, BackupSegmentLevel.BROKER, records(1, 1, BACKUP_POSITION));
    uploadEntries(
        1,
        HISTORY_ID,
        BackupSegmentLevel.BROKER,
        records(BACKUP_POSITION + 1, BACKUP_POSITION + 11, MARKER_POSITION + 10));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - streaming would only miss the records after the restore wiped the partition
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldRestoreToAMarkerPastEntriesUploadedAgainAfterAFailover() throws IOException {
    // given - a new leader resumed uploading at index 101, though 101 to 120 were uploaded already;
    // the last object is long enough for the walk back to meet both and the backup in one window
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, 1, BACKUP_POSITION);
    uploadLog(1, HISTORY_ID, BACKUP_POSITION + 1, BACKUP_POSITION + 20);
    uploadLog(1, HISTORY_ID, BACKUP_POSITION + 1, BACKUP_POSITION + 30);
    uploadLog(1, HISTORY_ID, BACKUP_POSITION + 31, MARKER_POSITION + 40);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldRestoreToAMarkerPastEntriesWithoutRecordsBetweenConsecutivePositions()
      throws IOException {
    // given - configuration entries 101 to 110 hold no records, and the record after the backup's
    // checkpoint follows them at index 111
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadEntries(1, HISTORY_ID, BackupSegmentLevel.BROKER, records(1, 1, BACKUP_POSITION));
    uploadEntries(
        1,
        HISTORY_ID,
        BackupSegmentLevel.BROKER,
        LongStream.rangeClosed(BACKUP_POSITION + 1, BACKUP_POSITION + 10)
            .mapToObj(RestoreValidatorUploadedLogTailTest::configurationEntry)
            .toList());
    uploadEntries(
        1,
        HISTORY_ID,
        BackupSegmentLevel.BROKER,
        records(BACKUP_POSITION + 11, BACKUP_POSITION + 1, MARKER_POSITION));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldRestoreToAMarkerBeforeAGapInTheUploadedLog() throws IOException {
    // given - markers at positions 150 and 190, and the log misses positions 161 to 180
    stubPartition(1, metadataWithMarkerPastAGap(), streamingBackup(1));
    uploadLog(1, HISTORY_ID, 1, MARKER_POSITION + 10);
    uploadLog(1, HISTORY_ID, MARKER_POSITION + 31, MARKER_POSITION + 50);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when - the time range ends at the marker past the gap
    final var result =
        validator.validate(
            timeRangeRequest(BACKUP_TIME.toString(), MARKER_TIME.plusSeconds(60).toString()));

    // then - the marker before the gap is the closest one the log can be restored to
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldRestoreToTheBackupWhenTheUploadedLogMissesEntriesRightAfterIt() throws IOException {
    // given - markers at positions 150 and 190, and the log misses positions 101 to 119
    stubPartition(1, metadataWithMarkerPastAGap(), streamingBackup(1));
    uploadLog(1, HISTORY_ID, 1, BACKUP_POSITION);
    uploadLog(1, HISTORY_ID, BACKUP_POSITION + 20, MARKER_POSITION + 50);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result =
        validator.validate(
            timeRangeRequest(BACKUP_TIME.toString(), MARKER_TIME.plusSeconds(60).toString()));

    // then
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldRestoreToAMarkerWhenTheUploadedLogHoldsEveryEntryFromTheBackupsCheckpoint()
      throws IOException {
    // given - the log was uploaded from the backup's checkpoint at index 100 on, and a
    // configuration entry without records follows it at index 101
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    final var checkpointAndConfiguration = new ArrayList<BackupSegmentEntry>();
    checkpointAndConfiguration.addAll(records(BACKUP_POSITION, BACKUP_POSITION, BACKUP_POSITION));
    checkpointAndConfiguration.add(configurationEntry(BACKUP_POSITION + 1));
    uploadEntries(1, HISTORY_ID, BackupSegmentLevel.BROKER, checkpointAndConfiguration);
    uploadEntries(
        1,
        HISTORY_ID,
        BackupSegmentLevel.BROKER,
        records(BACKUP_POSITION + 2, BACKUP_POSITION + 1, MARKER_POSITION));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldNotRestoreToAMarkerWhenTheEntryWithoutRecordsAfterTheCheckpointIsMissing()
      throws IOException {
    // given - the record after the backup's checkpoint at index 100 is at index 102, but no object
    // holds the checkpoint or the configuration entry at index 101 between them
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadEntries(
        1,
        HISTORY_ID,
        BackupSegmentLevel.BROKER,
        records(BACKUP_POSITION + 2, BACKUP_POSITION + 1, MARKER_POSITION));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - streaming would only miss entry 101 after the restore wiped the partition
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldReportACorruptObjectBetweenTheCheckpointAndTheMarkerAsInconsistent()
      throws IOException {
    // given - the latest object is valid, but the one before it is corrupt and nothing replaces it
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, 1, BACKUP_POSITION);
    corruptFooter(uploadLog(1, HISTORY_ID, BACKUP_POSITION + 1, BACKUP_POSITION + 20));
    uploadLog(1, HISTORY_ID, BACKUP_POSITION + 21, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - the corrupt object may hold the entries, so it must not pass for a gap
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft())
        .isInstanceOfSatisfying(
            RestoreFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo(Reason.BACKUPS_INCONSISTENT))
        .hasStackTraceContaining("ignored an invalid segment");
  }

  @Test
  void shouldRestoreToAMarkerPastACorruptObjectThatARollupReplaces() throws IOException {
    // given - a valid rollup holds the entries of the corrupt object
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, 1, BACKUP_POSITION);
    corruptFooter(uploadLog(1, HISTORY_ID, BACKUP_POSITION + 1, BACKUP_POSITION + 20));
    uploadEntries(
        1,
        HISTORY_ID,
        BackupSegmentLevel.ROLLUP,
        records(BACKUP_POSITION + 1, BACKUP_POSITION + 1, BACKUP_POSITION + 20));
    uploadLog(1, HISTORY_ID, BACKUP_POSITION + 21, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldRestoreToTheLastBackupWhenTheStoreExposesNoObjectStore() {
    // given
    doThrow(new UnsupportedOperationException()).when(backupStore).objectStore();
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldRestoreToTheLastBackupAgainAfterItWasRestoredIntoANewCluster() throws IOException {
    // given - a standalone restore without a configured cluster ID started a cluster with a new
    // ID, which publishes the restored partition's metadata under that ID
    stubPartition(1, metadata(1, 1, Optional.of("restored-cluster")), streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION + 10);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - neither log is proven to continue the backup, but the backup itself is restorable
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldNotReadTheUploadedLogOfALatestRangeStartingAfterFrom() {
    // given - the uploaded log cannot be read, and the latest range starts after `from`
    final var failingStore = failingObjectStore();
    when(backupStore.objectStore()).thenReturn(failingStore);
    stubPartition(1, metadataWithLaterRange(1), streamingBackup(1));
    stubBackup(1, LATER_BACKUP_ID, laterStreamingBackup());
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest(BACKUP_TIME.toString(), null));

    // then - the earlier range answers the request without the latest range's log
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldNotReadTheUploadedLogOfALatestRangeStartingPastTheExportedPosition() {
    // given - the uploaded log cannot be read, and the latest range starts past the exported
    // position
    final var failingStore = failingObjectStore();
    when(backupStore.objectStore()).thenReturn(failingStore);
    stubPartition(1, metadataWithLaterRange(1), streamingBackup(1));
    stubBackup(1, LATER_BACKUP_ID, laterStreamingBackup());
    final var validator = new RestoreValidator(1, backupStore, partition -> BACKUP_POSITION - 20);

    // when
    final var result = validator.validate(rdbmsRequest(null));

    // then - the earlier range answers the request without the latest range's log
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldRestoreToTheMarkerThatEveryPartitionsExportedPositionReaches() throws IOException {
    // given - partition 1 exported past the backup, partition 2 not; to is at the backup
    stubPartition(1, metadata(1, 2, Optional.of(CLUSTER_ID)), streamingBackup(2));
    stubPartition(2, metadata(2, 2, Optional.of(CLUSTER_ID)), streamingBackup(2));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    uploadLog(2, HISTORY_ID, MARKER_POSITION);
    final var validator =
        new RestoreValidator(
            2,
            backupStore,
            partition -> partition == 1 ? BACKUP_POSITION + 20 : BACKUP_POSITION - 20);

    // when
    final var result = validator.validate(rdbmsRequest(BACKUP_TIME.toString()));

    // then - the backup is below partition 1's exported position, the marker reaches both
    assertRestoredToMarker(result, 2);
  }

  @Test
  void shouldRestoreToAMarkerTakenBeforeItsBackupWasConfirmed() throws IOException {
    // given - the backup is stamped when confirmed, after the marker taken while it was uploaded
    final var confirmedAt = Instant.parse("2026-01-01T10:00:10Z");
    final var markerTakenAt = Instant.parse("2026-01-01T10:00:08Z");
    stubPartition(
        1,
        metadata(1, 1, Optional.of(CLUSTER_ID), confirmedAt, markerTakenAt),
        streamingBackup(1, confirmedAt));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, partition -> BACKUP_POSITION - 20);

    // when
    final var result = validator.validate(rdbmsRequest(markerTakenAt.toString()));

    // then - the marker is the checkpoint closest to `to`
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldProbeTheUploadedLogOfEveryPartitionWhenTheMarkerTimestampsDifferBetweenPartitions()
      throws IOException {
    // given - the same marker is taken slightly later on partition 2 than on partition 1, and the
    // range starts after the backup, so only the marker satisfies it
    stubPartition(1, metadata(1, 2, Optional.of(CLUSTER_ID), MARKER_TIME), streamingBackup(2));
    stubPartition(
        2, metadata(2, 2, Optional.of(CLUSTER_ID), MARKER_TIME.plusMillis(50)), streamingBackup(2));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    uploadLog(2, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(2, backupStore, null);

    // when - to is partition 1's marker timestamp
    final var result =
        validator.validate(
            timeRangeRequest(BACKUP_TIME.plusSeconds(1).toString(), MARKER_TIME.toString()));

    // then
    assertRestoredToMarker(result, 2);
  }

  @Test
  void shouldRestoreToTheMarkerWhenTheTimeRangeEndsBetweenTheBackupAndTheCloserMarker()
      throws IOException {
    // given
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when - the marker is closer to the end of the range than the backup
    final var result =
        validator.validate(
            timeRangeRequest(BACKUP_TIME.toString(), MARKER_TIME.minusSeconds(30).toString()));

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldRestoreToTheMarkerOfAnRdbmsExportedPastTheLastBackupWhenTheRangeEndsAtTheBackup()
      throws IOException {
    // given
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, partition -> BACKUP_POSITION + 20);

    // when - the backup does not reach the exported position, whatever the end of the range
    final var result =
        validator.validate(
            new RestoreRequest(
                "default",
                new TenantRestoreArguments(
                    new RestoreParameters(List.of(), null, BACKUP_TIME.toString()), "rdbms", true),
                false));

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldNotRestorePastABackupTakenBeforeAScaleUp() throws IOException {
    // given - one partition was backed up, then the group scaled up to two and took a marker
    stubPartition(1, metadata(1, 2, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(2, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - restoring the marker on partition 1 alone would wipe partition 2
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldNotReadTheUploadedLogPastABackupTakenBeforeAScaleUp() {
    // given - the uploaded log cannot be read, and the marker was taken after a scale-up
    final var failingStore = failingObjectStore();
    when(backupStore.objectStore()).thenReturn(failingStore);
    stubPartition(1, metadata(1, 2, Optional.of(CLUSTER_ID)), streamingBackup(1));
    final var validator = new RestoreValidator(2, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - the backup's descriptor rules out every marker, so the log is never needed
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldRestoreToAMarkerTakenWithTheBackupsPartitionsBeforeTheGroupScaledUp()
      throws IOException {
    // given - one partition was backed up and took the marker; the group has two partitions now
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(2, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - the marker holds the backup's partition alone, like the backup
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldNotRestoreToAMarkerTakenAfterAScaleUpTheConfiguredPartitionCountPredates()
      throws IOException {
    // given - the group scaled up to two partitions after the backup and took the marker; the
    // second partition published no metadata yet, and the configuration still names one partition
    stubPartition(
        1,
        metadata(1, OptionalInt.of(2), Optional.of(CLUSTER_ID), BACKUP_TIME, MARKER_TIME),
        streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - the marker names the partitions it was taken with, so nothing else is read
    assertRestoredTo(result, 1, BACKUP_POSITION);
    verify(backupStore, never()).loadBackupMetadata(2);
    verify(backupStore, never()).list(rangeEndWildcard(1));
  }

  @Test
  void shouldNotRestoreToAMarkerThatRecordedNoPartitionCount() throws IOException {
    // given - the marker was taken while scaling, or by a broker that did not record the count
    stubPartition(
        1,
        metadata(1, OptionalInt.empty(), Optional.of(CLUSTER_ID), BACKUP_TIME, MARKER_TIME),
        streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - it cannot prove the group still had only the backup's partitions
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldRestoreToAMarkerTakenWithTheBackupsPartitionsAfterOneThatRecordedNone()
      throws IOException {
    // given - after an upgrade, an 8.10 broker took a marker without a partition count before the
    // marker taken with the backup's partitions
    stubPartition(
        1,
        new BackupMetadata(
            BackupMetadata.VERSION,
            1,
            MARKER_TIME,
            List.of(
                backupEntry(),
                marker(
                    MARKER_ID,
                    MARKER_POSITION - 30,
                    MARKER_TIME.minusSeconds(60),
                    OptionalInt.empty()),
                marker(MARKER_ID + 1, MARKER_POSITION, MARKER_TIME, OptionalInt.of(1))),
            List.of(new RangeEntry(BACKUP_ID, BACKUP_ID)),
            Optional.of(CLUSTER_ID),
            Optional.of(TENANT_ID)),
        streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - the marker without a partition count does not keep the later one from being read
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldRestoreToAMarkerTakenWithTheBackupsPartitionsWithoutReadingOtherPartitions()
      throws IOException {
    // given - the partition after the backup's ones cannot be read
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    when(backupStore.loadBackupMetadata(2))
        .thenReturn(CompletableFuture.failedFuture(new RuntimeException("access denied")));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 1);
    verify(backupStore, never()).loadBackupMetadata(2);
  }

  @Test
  void shouldReportACorruptUploadedLogAsInconsistent() throws IOException {
    // given
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    corruptFooter(uploadLog(1, HISTORY_ID, MARKER_POSITION));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - retrying cannot repair it
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft())
        .isInstanceOfSatisfying(
            RestoreFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo(Reason.BACKUPS_INCONSISTENT))
        .hasStackTraceContaining("is corrupt");
  }

  @Test
  void shouldRestoreToAMarkerWhoseNewestObjectIsCorruptButReplacedByASibling() throws IOException {
    // given - the newest broker object, listed last, is corrupt, but a rollup ending at the same
    // index holds its entries
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, 1, BACKUP_POSITION);
    final var newest = records(BACKUP_POSITION + 1, BACKUP_POSITION + 1, MARKER_POSITION + 10);
    uploadEntries(1, HISTORY_ID, BackupSegmentLevel.ROLLUP, newest, "000000000000");
    corruptFooter(uploadEntries(1, HISTORY_ID, BackupSegmentLevel.BROKER, newest, "ffffffffffff"));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 1);
  }

  @Test
  void shouldReportACorruptNewestObjectThatNoSiblingReplacesAsInconsistent() throws IOException {
    // given - the newest object is corrupt, and only objects ending before it are valid
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, 1, BACKUP_POSITION);
    corruptFooter(uploadLog(1, HISTORY_ID, BACKUP_POSITION + 1, MARKER_POSITION + 10));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - the corrupt object may hold the marker, so the valid ones must not pass for the log
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft())
        .isInstanceOfSatisfying(
            RestoreFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo(Reason.BACKUPS_INCONSISTENT))
        .hasStackTraceContaining("is corrupt");
  }

  @Test
  void shouldShareOneDeadlineAcrossReadingTheUploadedLogsOfAllPartitions() throws Exception {
    // given - partition 1's log takes almost the whole timeout to read, partition 2's never ends
    final var now = new AtomicReference<>(Instant.parse("2026-01-01T12:00:00Z"));
    final var interrupted = new CountDownLatch(1);
    final var partitionOneRead = new AtomicBoolean();
    final var slowStore =
        new ForwardingObjectStore(objectStore) {
          @Override
          public List<StoredObject> list(
              final String prefix, final @Nullable String startAfter, final int limit) {
            if (prefix.contains("/1/")) {
              if (partitionOneRead.compareAndSet(false, true)) {
                now.updateAndGet(instant -> instant.plusMillis(9_800));
              }
              return super.list(prefix, startAfter, limit);
            }
            try {
              new CountDownLatch(1).await();
            } catch (final InterruptedException e) {
              interrupted.countDown();
              Thread.currentThread().interrupt();
            }
            throw new IllegalStateException("interrupted");
          }
        };
    when(backupStore.objectStore()).thenReturn(slowStore);
    stubPartition(1, metadata(1, 2, Optional.of(CLUSTER_ID)), streamingBackup(2));
    stubPartition(2, metadata(2, 2, Optional.of(CLUSTER_ID)), streamingBackup(2));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var validator = new RestoreValidator(2, backupStore, null, now::get);

    // when
    final var started = System.nanoTime();
    final var result = validator.validate(timeRangeRequest());

    // then - partition 2 only gets what is left of the timeout, and is interrupted when it ends
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft())
        .isInstanceOfSatisfying(
            RestoreFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo(Reason.BACKUP_STORE_UNAVAILABLE))
        .hasMessageContaining("Timed out");
    assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void shouldHoldTheLookupPermitOfATimedOutProbeUntilTheStoreCompletesTheLookup() throws Exception {
    // given - the lookup of partition 1's backup does not complete until the test completes it
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var pendingLookup = new CompletableFuture<Collection<BackupStatus>>();
    when(backupStore.list(rangeEndWildcard(1))).thenReturn(pendingLookup);
    // while expiring, every read after the first one of a request finds the deadline 200ms away
    final var start = Instant.parse("2026-01-01T12:00:00Z");
    final var expiring = new AtomicBoolean(true);
    final var reads = new AtomicInteger();
    final var validator =
        new RestoreValidator(
            1,
            backupStore,
            null,
            () -> expiring.get() && reads.getAndIncrement() > 0 ? start.plusMillis(9_800) : start);

    // when - as many requests as there are permits time out waiting for the lookup
    for (int request = 0; request < 8; request++) {
      reads.set(0);
      assertThat(validator.validate(timeRangeRequest()).getLeft())
          .hasMessageContaining("Timed out");
    }
    reads.set(0);
    final var blocked = validator.validate(timeRangeRequest());

    // then - the store keeps running the lookups, which hold every permit, so the next request
    // times out without starting another one
    assertThat(blocked.getLeft()).hasMessageContaining("Timed out");
    assertThat(pendingLookup).isNotCancelled();
    verify(backupStore, times(8)).list(rangeEndWildcard(1));

    // when - the store completes the lookups
    pendingLookup.complete(List.of(completedStatus(1, BACKUP_ID, streamingBackup(1))));
    expiring.set(false);
    final var result = validator.validate(timeRangeRequest());

    // then - their permits are free again
    assertRestoredToMarker(result, 1);
    verify(backupStore, times(9)).list(rangeEndWildcard(1));
  }

  @Test
  void shouldProbeSegmentsOfOnePartitionInParallel() throws IOException {
    // given
    final var window = stubPartitionWithParallelReads(1, 1);
    final var reading = new CountDownLatch(2);
    when(backupStore.objectStore())
        .thenReturn(
            new ForwardingObjectStore(objectStore) {
              @Override
              public Optional<byte[]> getRange(
                  final String key, final long offset, final int length) {
                if (window.contains(key)) {
                  awaitConcurrentReads(reading);
                }
                return super.getRange(key, offset, length);
              }
            });

    // when
    final var result = new RestoreValidator(1, backupStore, null).validate(timeRangeRequest());

    // then
    assertRestoredToMarker(result, 1);
    assertThat(reading.getCount()).isZero();
  }

  @Test
  void shouldMakeProgressWithAllEightWorkersReadingPartitions() throws IOException {
    // given - exported positions require the logs of all nine partitions in one batch
    for (int partition = 1; partition <= 9; partition++) {
      stubPartitionWithParallelReads(partition, 9);
    }
    final var listing = new CountDownLatch(8);
    final var readers = ConcurrentHashMap.<Thread>newKeySet();
    when(backupStore.objectStore())
        .thenReturn(
            new ForwardingObjectStore(objectStore) {
              @Override
              public List<StoredObject> list(
                  final String prefix, final @Nullable String startAfter, final int limit) {
                readers.add(Thread.currentThread());
                awaitConcurrentReads(listing);
                return super.list(prefix, startAfter, limit);
              }

              @Override
              public Optional<byte[]> getRange(
                  final String key, final long offset, final int length) {
                readers.add(Thread.currentThread());
                return super.getRange(key, offset, length);
              }
            });
    final var validator = new RestoreValidator(9, backupStore, partition -> BACKUP_POSITION + 20);

    // when
    final var result = validator.validate(rdbmsRequest(null));

    // then - the same eight workers must read the footers inline to make progress
    assertRestoredToMarker(result, 9);
    assertThat(listing.getCount()).isZero();
    assertThat(readers).hasSize(8);
  }

  @Test
  void shouldInterruptParallelFooterReadsAtTheSharedDeadline() throws Exception {
    // given - partition 1 spends nine seconds of the ten-second deadline
    stubPartition(1, metadata(1, 2, Optional.of(CLUSTER_ID)), streamingBackup(2));
    final var first = uploadLog(1, HISTORY_ID, MARKER_POSITION);
    final var window = stubPartitionWithParallelReads(2, 2);
    final var now = new AtomicReference<>(BACKUP_TIME);
    final var interrupted = new CountDownLatch(2);
    final var readers = new ConcurrentHashMap<String, Thread>();
    when(backupStore.objectStore())
        .thenReturn(
            new ForwardingObjectStore(objectStore) {
              @Override
              public Optional<byte[]> getRange(
                  final String key, final long offset, final int length) {
                if (key.equals(first)) {
                  now.set(BACKUP_TIME.plusSeconds(9));
                } else if (window.contains(key)) {
                  readers.put(key, Thread.currentThread());
                  try {
                    new CountDownLatch(1).await();
                  } catch (final InterruptedException e) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                  }
                }
                return super.getRange(key, offset, length);
              }
            });
    final var validator = new RestoreValidator(2, backupStore, null, now::get);

    // when
    final var started = System.nanoTime();
    final var result = validator.validate(timeRangeRequest());

    // then - neither footer read gets a fresh timeout
    assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
    assertThat(result.getLeft()).hasMessageContaining("Timed out");
    assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(readers).containsOnlyKeys(window);
    assertThat(readers.values()).doesNotHaveDuplicates();
  }

  private List<String> stubPartitionWithParallelReads(final int partition, final int count)
      throws IOException {
    stubPartition(
        partition, metadata(partition, count, Optional.of(CLUSTER_ID)), streamingBackup(count));
    // The second backward window [107, 128] spans two objects.
    uploadLog(partition, HISTORY_ID, 1, 106);
    final var first = uploadLog(partition, HISTORY_ID, 107, 117);
    final var second = uploadLog(partition, HISTORY_ID, 118, 128);
    uploadLog(partition, HISTORY_ID, 129, MARKER_POSITION);
    return List.of(first, second);
  }

  private static void awaitConcurrentReads(final CountDownLatch reading) {
    reading.countDown();
    try {
      if (!reading.await(2, TimeUnit.SECONDS)) {
        throw new IllegalStateException("Segment reads did not overlap");
      }
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  @Test
  void shouldReadTheUploadedLogOnTheBoundedProbeThreadsOnly() throws IOException {
    // given - the log spans several objects, whose footers are read while walking it
    final var readingThreads = ConcurrentHashMap.<String>newKeySet();
    final var recordingStore =
        new ForwardingObjectStore(objectStore) {
          @Override
          public Optional<byte[]> get(final String key) {
            readingThreads.add(Thread.currentThread().getName());
            return super.get(key);
          }

          @Override
          public Optional<byte[]> getRange(final String key, final long offset, final int length) {
            readingThreads.add(Thread.currentThread().getName());
            return super.getRange(key, offset, length);
          }

          @Override
          public Optional<InputStream> openStream(final String key) {
            readingThreads.add(Thread.currentThread().getName());
            return super.openStream(key);
          }

          @Override
          public Optional<InputStream> openRange(
              final String key, final long offset, final long length) {
            readingThreads.add(Thread.currentThread().getName());
            return super.openRange(key, offset, length);
          }
        };
    when(backupStore.objectStore()).thenReturn(recordingStore);
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    uploadLog(1, HISTORY_ID, 1, BACKUP_POSITION);
    uploadLog(1, HISTORY_ID, BACKUP_POSITION + 1, BACKUP_POSITION + 20);
    uploadLog(1, HISTORY_ID, BACKUP_POSITION + 21, MARKER_POSITION);
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - no read runs on a thread of its own, which interrupting a probe would not stop
    assertRestoredToMarker(result, 1);
    assertThat(readingThreads).isNotEmpty().allMatch(name -> name.startsWith("restore-log-tail-"));
  }

  private static ObjectStore failingObjectStore() {
    final var failingStore = mock(ObjectStore.class);
    when(failingStore.list(any(), any(), anyInt()))
        .thenThrow(new IllegalStateException("access denied"));
    return failingStore;
  }

  @Test
  void shouldRestoreTheBackupTakenAtTheEndOfTheTimeRangeWithoutReadingTheUploadedLog() {
    // given - the uploaded log cannot be read
    final var failingStore = failingObjectStore();
    when(backupStore.objectStore()).thenReturn(failingStore);
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when - the time range starts and ends when the backup was taken
    final var result =
        validator.validate(timeRangeRequest(BACKUP_TIME.toString(), BACKUP_TIME.toString()));

    // then - no marker after the backup can be closer to the end of the range
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldRestoreTheBackupCloserToTheEndOfTheTimeRangeWithoutReadingTheUploadedLog() {
    // given - the uploaded log cannot be read, and the range ends a minute after the backup, four
    // minutes before the marker after it
    final var failingStore = failingObjectStore();
    when(backupStore.objectStore()).thenReturn(failingStore);
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result =
        validator.validate(
            timeRangeRequest(BACKUP_TIME.toString(), BACKUP_TIME.plusSeconds(60).toString()));

    // then - the marker could not be chosen even if the log reached it
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldRestoreToAMarkerBetweenBackupsOfPartition1ThatOnlyTheUploadedLogOfPartition2Holds()
      throws IOException {
    // given - partition 1 took backup 3 after the marker, partition 2 only uploaded its log past
    // the marker after backup 1
    final var markerTime = BACKUP_TIME.plusSeconds(120);
    final var laterBackupTime = BACKUP_TIME.plusSeconds(300);
    stubPartition(
        1,
        new BackupMetadata(
            BackupMetadata.VERSION,
            1,
            laterBackupTime,
            List.of(
                backupEntry(),
                marker(MARKER_ID, MARKER_POSITION, markerTime, OptionalInt.of(2)),
                new CheckpointEntry(
                    LATER_BACKUP_ID,
                    LATER_BACKUP_POSITION,
                    laterBackupTime,
                    CheckpointType.SCHEDULED_BACKUP,
                    OptionalLong.of(1))),
            List.of(new RangeEntry(BACKUP_ID, LATER_BACKUP_ID)),
            Optional.of(CLUSTER_ID),
            Optional.of(TENANT_ID)),
        streamingBackup(2));
    stubBackup(
        1,
        LATER_BACKUP_ID,
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(1),
            LATER_BACKUP_POSITION,
            2,
            "8.11.0",
            laterBackupTime,
            CheckpointType.SCHEDULED_BACKUP,
            Optional.of(HISTORY_ID),
            Optional.of(CLUSTER_ID),
            Optional.of(TENANT_ID)));
    stubPartition(
        2, metadata(2, 2, Optional.of(CLUSTER_ID), BACKUP_TIME, markerTime), streamingBackup(2));
    uploadLog(2, HISTORY_ID, MARKER_POSITION + 10);
    final var validator = new RestoreValidator(2, backupStore, null);

    // when - to is the marker's time
    final var result =
        validator.validate(timeRangeRequest(BACKUP_TIME.toString(), markerTime.toString()));

    // then - backup 1 is restorable from the backups alone, but the marker is closer to `to`
    assertThat(result.isRight())
        .describedAs(
            "validation succeeds, but failed with %s", result.isLeft() ? result.getLeft() : null)
        .isTrue();
    assertThat(result.get().partitions())
        .containsExactlyInAnyOrderEntriesOf(
            Map.of(
                1,
                new PartitionRestore(
                    new TreeSet<>(List.of(BACKUP_ID, LATER_BACKUP_ID)),
                    OptionalLong.of(MARKER_POSITION)),
                2,
                new PartitionRestore(
                    new TreeSet<>(List.of(BACKUP_ID)), OptionalLong.of(MARKER_POSITION))));
  }

  @Test
  void
      shouldNotReadTheUploadedLogWhenOnlyAMarkerBeforeTheLatestRangeIsCloserToTheEndOfTheTimeRange() {
    // given - the uploaded log cannot be read; the marker between the ranges is closest to `to`
    // but no range holds it, while the marker after the latest range is farther away
    final var failingStore = failingObjectStore();
    when(backupStore.objectStore()).thenReturn(failingStore);
    stubPartition(1, metadataWithLaterRange(1), streamingBackup(1));
    stubBackup(1, LATER_BACKUP_ID, laterStreamingBackup());
    final var validator =
        new RestoreValidator(1, backupStore, partition -> LATER_BACKUP_POSITION - 50);

    // when
    final var result = validator.validate(rdbmsRequest(MARKER_TIME.toString()));

    // then - no log can make the marker restorable, so the latest range's backup is restored
    assertThat(result.isRight())
        .describedAs(
            "validation succeeds, but failed with %s", result.isLeft() ? result.getLeft() : null)
        .isTrue();
    assertThat(result.get().partitions())
        .containsExactlyEntriesOf(
            Map.of(
                1,
                new PartitionRestore(
                    new TreeSet<>(List.of(LATER_BACKUP_ID)),
                    OptionalLong.of(LATER_BACKUP_POSITION))));
  }

  @Test
  void shouldReadTheUploadedLogWhenAMarkerAfterTheLatestRangeIsCloserToTheEndOfTheTimeRange()
      throws IOException {
    // given
    stubPartition(1, metadataWithLaterRange(1), streamingBackup(1));
    stubBackup(1, LATER_BACKUP_ID, laterStreamingBackup());
    uploadLog(1, HISTORY_ID, LATER_BACKUP_POSITION + 50);
    final var validator =
        new RestoreValidator(1, backupStore, partition -> LATER_BACKUP_POSITION - 50);

    // when - to is the time of the marker after the latest range
    final var result =
        validator.validate(rdbmsRequest(LATER_BACKUP_TIME.plusSeconds(60).toString()));

    // then
    assertThat(result.isRight())
        .describedAs(
            "validation succeeds, but failed with %s", result.isLeft() ? result.getLeft() : null)
        .isTrue();
    assertThat(result.get().partitions())
        .containsExactlyEntriesOf(
            Map.of(
                1,
                new PartitionRestore(
                    new TreeSet<>(List.of(LATER_BACKUP_ID)),
                    OptionalLong.of(LATER_BACKUP_POSITION + 50))));
  }

  @Test
  void shouldNotReadObjectsBelowTheBackupsSnapshotWhenCheckingTheUploadedLogForGaps()
      throws IOException {
    // given - the backup's checkpoint record at position 100 is held below the snapshot's index
    // 5000, and the entries from the snapshot's index on start at position 101
    final var snapshotId = "5000-1-90-90-0";
    final var readKeys = ConcurrentHashMap.<String>newKeySet();
    when(backupStore.objectStore())
        .thenReturn(
            new ForwardingObjectStore(objectStore) {
              @Override
              public Optional<byte[]> getRange(
                  final String key, final long offset, final int length) {
                readKeys.add(key);
                return super.getRange(key, offset, length);
              }

              @Override
              public Optional<InputStream> openRange(
                  final String key, final long offset, final long length) {
                readKeys.add(key);
                return super.openRange(key, offset, length);
              }
            });
    stubPartition(
        1,
        metadata(1, 1, Optional.of(CLUSTER_ID)),
        new BackupDescriptorImpl(
            Optional.of(snapshotId),
            OptionalLong.of(1),
            BACKUP_POSITION,
            1,
            "8.11.0",
            BACKUP_TIME,
            CheckpointType.SCHEDULED_BACKUP,
            Optional.of(HISTORY_ID),
            Optional.of(CLUSTER_ID),
            Optional.of(TENANT_ID)));
    final var belowSnapshot =
        uploadEntries(1, HISTORY_ID, BackupSegmentLevel.BROKER, records(4990, 91, 100));
    uploadEntries(1, HISTORY_ID, BackupSegmentLevel.BROKER, records(5000, 101, 160));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - the uploaded log is only checked from the snapshot's index on, so it does not prove
    // the entries after the checkpoint, and the backup itself is restored
    assertRestoredTo(result, 1, BACKUP_POSITION);
    assertThat(readKeys).isNotEmpty().doesNotContain(belowSnapshot);
  }

  @Test
  void shouldRestoreTheBackupTakenAtToAndPastTheExportedPositionWithoutReadingTheUploadedLog() {
    // given - the uploaded log cannot be read, and the backup covers the exported position
    final var failingStore = failingObjectStore();
    when(backupStore.objectStore()).thenReturn(failingStore);
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    final var validator = new RestoreValidator(1, backupStore, partition -> BACKUP_POSITION - 20);

    // when
    final var result = validator.validate(rdbmsRequest(BACKUP_TIME.toString()));

    // then
    assertRestoredTo(result, 1, BACKUP_POSITION);
  }

  @Test
  void shouldFailWhenReadingTheUploadedLogFails() {
    // given - the store denies listing the log, which no retry resolves
    final var failingStore = failingObjectStore();
    when(backupStore.objectStore()).thenReturn(failingStore);
    stubPartition(1, metadata(1, 1, Optional.of(CLUSTER_ID)), streamingBackup(1));
    final var validator = new RestoreValidator(1, backupStore, null);

    // when
    final var result = validator.validate(timeRangeRequest());

    // then - a broken store must not resolve to an earlier restore point
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft())
        .isInstanceOfSatisfying(
            RestoreFailure.class,
            failure -> assertThat(failure.reason()).isEqualTo(Reason.BACKUP_STORE_UNAVAILABLE))
        .hasRootCauseMessage("access denied");
  }

  private static void assertRestoredToMarker(
      final Either<Exception, RestoreResolvedRequest> result, final int partitionCount) {
    assertRestoredTo(result, partitionCount, MARKER_POSITION);
  }

  private static void assertRestoredTo(
      final Either<Exception, RestoreResolvedRequest> result,
      final int partitionCount,
      final long position) {
    assertThat(result.isRight())
        .describedAs(
            "validation succeeds, but failed with %s", result.isLeft() ? result.getLeft() : null)
        .isTrue();
    final var expected =
        new PartitionRestore(new TreeSet<>(List.of(BACKUP_ID)), OptionalLong.of(position));
    for (int partition = 1; partition <= partitionCount; partition++) {
      assertThat(result.get().partitions()).containsEntry(partition, expected);
    }
    assertThat(result.get().partitions()).hasSize(partitionCount);
  }

  private static RestoreRequest timeRangeRequest() {
    return timeRangeRequest(BACKUP_TIME.toString(), MARKER_TIME.toString());
  }

  private static RestoreRequest rdbmsRequest(final @Nullable String to) {
    return new RestoreRequest(
        "default",
        new TenantRestoreArguments(new RestoreParameters(List.of(), null, to), "rdbms", true),
        false);
  }

  private static RestoreRequest timeRangeRequest(final String from, final @Nullable String to) {
    return new RestoreRequest(
        "default",
        new TenantRestoreArguments(new RestoreParameters(List.of(), from, to), "none", true),
        false);
  }

  /**
   * A backup, a marker after it taken while the group had {@code partitionCount} partitions, and a
   * range ending at the backup.
   */
  private static BackupMetadata metadata(
      final int partitionId, final int partitionCount, final Optional<String> clusterId) {
    return metadata(partitionId, partitionCount, clusterId, MARKER_TIME);
  }

  private static BackupMetadata metadata(
      final int partitionId,
      final int partitionCount,
      final Optional<String> clusterId,
      final Instant markerTime) {
    return metadata(
        partitionId, OptionalInt.of(partitionCount), clusterId, BACKUP_TIME, markerTime);
  }

  private static BackupMetadata metadata(
      final int partitionId,
      final int partitionCount,
      final Optional<String> clusterId,
      final Instant backupTime,
      final Instant markerTime) {
    return metadata(partitionId, OptionalInt.of(partitionCount), clusterId, backupTime, markerTime);
  }

  private static BackupMetadata metadata(
      final int partitionId,
      final OptionalInt markerPartitionCount,
      final Optional<String> clusterId,
      final Instant backupTime,
      final Instant markerTime) {
    return new BackupMetadata(
        BackupMetadata.VERSION,
        partitionId,
        markerTime,
        List.of(
            backupEntry(backupTime),
            marker(MARKER_ID, MARKER_POSITION, markerTime, markerPartitionCount)),
        List.of(new RangeEntry(BACKUP_ID, BACKUP_ID)),
        clusterId,
        Optional.of(TENANT_ID));
  }

  /** The backup, a marker at {@link #MARKER_POSITION}, and one 40 positions later. */
  private static BackupMetadata metadataWithMarkerPastAGap() {
    return new BackupMetadata(
        BackupMetadata.VERSION,
        1,
        MARKER_TIME.plusSeconds(60),
        List.of(
            backupEntry(),
            marker(MARKER_ID, MARKER_POSITION, MARKER_TIME, OptionalInt.of(1)),
            marker(
                MARKER_ID + 1,
                MARKER_POSITION + 40,
                MARKER_TIME.plusSeconds(60),
                OptionalInt.of(1))),
        List.of(new RangeEntry(BACKUP_ID, BACKUP_ID)),
        Optional.of(CLUSTER_ID),
        Optional.of(TENANT_ID));
  }

  private static CheckpointEntry backupEntry() {
    return backupEntry(BACKUP_TIME);
  }

  private static CheckpointEntry backupEntry(final Instant backupTime) {
    return new CheckpointEntry(
        BACKUP_ID,
        BACKUP_POSITION,
        backupTime,
        CheckpointType.SCHEDULED_BACKUP,
        OptionalLong.of(1));
  }

  /**
   * A backup and a marker after it in a range of their own, then a later backup that starts a new
   * range, with a marker after it.
   */
  private static BackupMetadata metadataWithLaterRange(final int partitionId) {
    return new BackupMetadata(
        BackupMetadata.VERSION,
        partitionId,
        LATER_BACKUP_TIME,
        List.of(
            new CheckpointEntry(
                BACKUP_ID,
                BACKUP_POSITION,
                BACKUP_TIME,
                CheckpointType.SCHEDULED_BACKUP,
                OptionalLong.of(1)),
            marker(MARKER_ID, MARKER_POSITION, MARKER_TIME, OptionalInt.of(1)),
            new CheckpointEntry(
                LATER_BACKUP_ID,
                LATER_BACKUP_POSITION,
                LATER_BACKUP_TIME,
                CheckpointType.SCHEDULED_BACKUP,
                OptionalLong.of(LATER_BACKUP_POSITION - 50)),
            marker(
                LATER_BACKUP_ID + 1,
                LATER_BACKUP_POSITION + 50,
                LATER_BACKUP_TIME.plusSeconds(60),
                OptionalInt.of(1))),
        List.of(
            new RangeEntry(BACKUP_ID, BACKUP_ID), new RangeEntry(LATER_BACKUP_ID, LATER_BACKUP_ID)),
        Optional.of(CLUSTER_ID),
        Optional.of(TENANT_ID));
  }

  private static CheckpointEntry marker(
      final long id,
      final long position,
      final Instant timestamp,
      final OptionalInt numberOfPartitions) {
    return new CheckpointEntry(
        id,
        position,
        timestamp,
        CheckpointType.MARKER,
        OptionalLong.empty(),
        Optional.empty(),
        numberOfPartitions);
  }

  private static BackupDescriptor streamingBackup(final int partitionCount) {
    return streamingBackup(partitionCount, BACKUP_TIME);
  }

  private static BackupDescriptor streamingBackup(
      final int partitionCount, final Instant backupTime) {
    return new BackupDescriptorImpl(
        Optional.empty(),
        OptionalLong.of(1),
        BACKUP_POSITION,
        partitionCount,
        "8.11.0",
        backupTime,
        CheckpointType.SCHEDULED_BACKUP,
        Optional.of(HISTORY_ID),
        Optional.of(CLUSTER_ID),
        Optional.of(TENANT_ID));
  }

  private static BackupDescriptor laterStreamingBackup() {
    return new BackupDescriptorImpl(
        Optional.empty(),
        OptionalLong.of(LATER_BACKUP_POSITION - 50),
        LATER_BACKUP_POSITION,
        1,
        "8.11.0",
        LATER_BACKUP_TIME,
        CheckpointType.SCHEDULED_BACKUP,
        Optional.of(HISTORY_ID),
        Optional.of(CLUSTER_ID),
        Optional.of(TENANT_ID));
  }

  private static BackupDescriptor legacyBackup() {
    return new BackupDescriptorImpl(
        Optional.empty(),
        OptionalLong.of(1),
        BACKUP_POSITION,
        1,
        "8.10.0",
        BACKUP_TIME,
        CheckpointType.SCHEDULED_BACKUP);
  }

  private void stubPartition(
      final int partitionId, final BackupMetadata metadata, final BackupDescriptor descriptor) {
    stubMetadata(partitionId, metadata);
    stubBackup(partitionId, BACKUP_ID, descriptor);
  }

  private void stubMetadata(final int partitionId, final BackupMetadata metadata) {
    when(backupStore.loadBackupMetadata(partitionId))
        .thenReturn(CompletableFuture.completedFuture(Optional.of(serialize(metadata))));
  }

  private void stubBackup(
      final int partitionId, final long backupId, final BackupDescriptor descriptor) {
    final var status = completedStatus(partitionId, backupId, descriptor);
    when(backupStore.list(backupWildcard(partitionId, backupId)))
        .thenReturn(CompletableFuture.completedFuture(List.of(status)));
    final var everyPartition = statusesByBackup.computeIfAbsent(backupId, id -> new ArrayList<>());
    everyPartition.add(status);
    when(backupStore.list(
            new BackupIdentifierWildcardImpl(
                Optional.empty(), Optional.empty(), CheckpointPattern.of(backupId))))
        .thenReturn(CompletableFuture.completedFuture(List.copyOf(everyPartition)));
  }

  private static BackupStatus completedStatus(
      final int partitionId, final long backupId, final BackupDescriptor descriptor) {
    return new BackupStatusImpl(
        new BackupIdentifierImpl(1, partitionId, backupId),
        Optional.of(descriptor),
        BackupStatusCode.COMPLETED,
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  private static BackupIdentifierWildcardImpl rangeEndWildcard(final int partitionId) {
    return backupWildcard(partitionId, BACKUP_ID);
  }

  private static BackupIdentifierWildcardImpl backupWildcard(
      final int partitionId, final long backupId) {
    return new BackupIdentifierWildcardImpl(
        Optional.empty(), Optional.of(partitionId), CheckpointPattern.of(backupId));
  }

  /**
   * Uploads one record per entry, at index and position 1 up to {@code lastPosition}, and returns
   * the segment's key.
   */
  private String uploadLog(final int partitionId, final UUID historyId, final long lastPosition)
      throws IOException {
    return uploadLog(partitionId, historyId, 1, lastPosition);
  }

  /**
   * Uploads one record per entry, at index and position {@code firstPosition} up to {@code
   * lastPosition}, as one segment, and returns its key.
   */
  private String uploadLog(
      final int partitionId,
      final UUID historyId,
      final long firstPosition,
      final long lastPosition)
      throws IOException {
    return uploadEntries(
        partitionId,
        historyId,
        BackupSegmentLevel.BROKER,
        records(firstPosition, firstPosition, lastPosition));
  }

  /** Uploads the given entries as one segment of the given level, and returns its key. */
  private String uploadEntries(
      final int partitionId,
      final UUID historyId,
      final BackupSegmentLevel level,
      final List<BackupSegmentEntry> entries)
      throws IOException {
    return uploadEntries(
        partitionId,
        historyId,
        level,
        entries,
        BackupSegmentKey.random(
                new LogId(CLUSTER_ID, TENANT_ID, partitionId), historyId, entries.getLast().index())
            .rand());
  }

  /**
   * Uploads the given entries as one segment of the given level, under a key with the given random
   * suffix, which orders segments ending at the same index, and returns its key.
   */
  private String uploadEntries(
      final int partitionId,
      final UUID historyId,
      final BackupSegmentLevel level,
      final List<BackupSegmentEntry> entries,
      final String rand)
      throws IOException {
    final var logId = new LogId(CLUSTER_ID, TENANT_ID, partitionId);
    objectStore.put(
        logId.historyManifestKey(historyId),
        HistoryManifest.root(historyId, partitionId, BACKUP_TIME).toJson());
    final var out = new ByteArrayOutputStream();
    try (final var writer =
        BackupSegmentWriter.open(
            out, logId, historyId, BackupSegmentWriter.Options.DEFAULT.withLevel(level))) {
      for (final var entry : entries) {
        writer.append(entry);
      }
      writer.finish();
    }
    final var key = new BackupSegmentKey(logId, historyId, entries.getLast().index(), rand).key();
    objectStore.put(key, out.toByteArray());
    return key;
  }

  /**
   * Entries holding one record each, from index {@code firstIndex} and position {@code
   * firstPosition} up to position {@code lastPosition}.
   */
  private static List<BackupSegmentEntry> records(
      final long firstIndex, final long firstPosition, final long lastPosition) {
    return LongStream.rangeClosed(firstPosition, lastPosition)
        .mapToObj(
            position ->
                BackupSegmentEntry.create(
                    firstIndex + position - firstPosition,
                    position,
                    TestRaftEntries.applicationEntry(position, 1)))
        .toList();
  }

  /** A configuration entry at {@code index}, which holds no records. */
  private static BackupSegmentEntry configurationEntry(final long index) {
    return BackupSegmentEntry.create(index, -1, TestRaftEntries.configurationEntry());
  }

  /** Flips a bit of the object's footer, so reading it fails. */
  private void corruptFooter(final String key) {
    final var corrupt = objectStore.get(key).orElseThrow();
    corrupt[corrupt.length - 60] ^= 0x01;
    objectStore.put(key, corrupt);
  }

  private static byte[] serialize(final BackupMetadata metadata) {
    try {
      return MAPPER.writeValueAsBytes(metadata);
    } catch (final JsonProcessingException e) {
      throw new RuntimeException(e);
    }
  }
}
