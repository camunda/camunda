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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreParameters;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreRequest;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreResolvedRequest;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.TenantRestoreArguments;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.restore.RestoreFailure;
import io.camunda.zeebe.restore.RestoreFailure.Reason;
import io.camunda.zeebe.restore.RestorePointResolver.RestorableBackups;
import io.camunda.zeebe.util.Either;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.function.IntFunction;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Exercises {@link RestoreValidator#validate(RestoreRequest)} against a mocked {@link BackupStore}.
 * {@code validate} reports every failure as an {@link Either.Left}. On success, it resolves the
 * request into a {@link RestoreResolvedRequest} carrying the checkpoint ids to restore per
 * partition.
 */
final class RestoreValidatorResolverTest {

  private static final Instant CHECKPOINT_TIMESTAMP = Instant.parse("2026-01-01T10:00:00Z");
  private static final long CHECKPOINT_POSITION = 100L;

  /**
   * Matches how {@code RestoreApp} wires an rdbms secondary storage: an exported-position supplier
   * is only present for real RDBMS setups, which is what allows the null/null "auto lookup the
   * latest common checkpoint" request to be resolved at all - see {@link
   * RestoreValidator#findBackups}.
   */
  private static final IntFunction<Long> EXPORTED_POSITIONS = partitionId -> 50L;

  private final BackupStore backupStore = mock(BackupStore.class);

  /** Like a store that uploads no log continuously, so restore points end at backups. */
  @BeforeEach
  void stubNoObjectStore() {
    when(backupStore.objectStore()).thenThrow(new UnsupportedOperationException());
  }

  @Test
  void shouldRejectWhenNoBackupStoreIsConfigured() {
    // given
    final var validator = new RestoreValidator(1, null, null);

    // when
    final var result = validator.validate(rdbmsRequest());

    // then
    assertThat(assertInvalid(result))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("Cannot restore: no backup store is configured on this broker.");
  }

  private static void assertValid(
      final Either<Exception, RestoreResolvedRequest> result,
      final Map<Integer, PartitionRestore> expectedPartitions,
      final boolean expectedDryRun) {
    assertThat(result.isRight()).isTrue();
    final var resolved = result.get();
    assertThat(resolved.dryRun()).isEqualTo(expectedDryRun);
    assertThat(resolved.partitions()).isEqualTo(expectedPartitions);
  }

  private static RuntimeException assertInvalid(
      final Either<Exception, RestoreResolvedRequest> result) {
    assertThat(result.isLeft()).isTrue();
    assertThat(result.getLeft()).isInstanceOf(RuntimeException.class);
    return (RuntimeException) result.getLeft();
  }

  private void stubMetadata(final int partitionId, final BackupMetadata metadata) {
    when(backupStore.loadBackupMetadata(partitionId))
        .thenReturn(CompletableFuture.completedFuture(Optional.of(serialize(metadata))));
  }

  private void stubBackupExists(final long backupId, final int partitionCount) {
    when(backupStore.list(any(BackupIdentifierWildcard.class)))
        .thenReturn(CompletableFuture.completedFuture(completedBackups(backupId, partitionCount)));
  }

  /** Stubs the backup the validator reads the partition count to restore from. */
  private void stubBackupPartitionCount(final long backupId, final int partitionCount) {
    final var anyPartition =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), CheckpointPattern.of(backupId));
    when(backupStore.list(anyPartition))
        .thenReturn(CompletableFuture.completedFuture(completedBackups(backupId, partitionCount)));
  }

  /** The completed backup on each of the partitions it was taken with. */
  private static List<BackupStatus> completedBackups(
      final long backupId, final int partitionCount) {
    return IntStream.rangeClosed(1, partitionCount)
        .mapToObj(partitionId -> completedBackup(partitionId, backupId, partitionCount))
        .toList();
  }

  private static BackupStatus completedBackup(
      final int partitionId, final long backupId, final int partitionCount) {
    return new BackupStatusImpl(
        new BackupIdentifierImpl(1, partitionId, backupId),
        Optional.of(
            new BackupDescriptorImpl(
                Optional.empty(),
                OptionalLong.empty(),
                backupId * 10,
                partitionCount,
                "8.10.0",
                CHECKPOINT_TIMESTAMP,
                CheckpointType.SCHEDULED_BACKUP)),
        BackupStatusCode.COMPLETED,
        Optional.empty(),
        Optional.empty(),
        Optional.empty());
  }

  /** Stubs the statuses of the given backup on every partition. */
  private void stubBackupStatuses(final long backupId, final List<BackupStatus> statuses) {
    when(backupStore.list(
            new BackupIdentifierWildcardImpl(
                Optional.empty(), Optional.empty(), CheckpointPattern.of(backupId))))
        .thenReturn(CompletableFuture.completedFuture(statuses));
  }

  private static BackupStatus failedBackup(final int partitionId, final long backupId) {
    return new BackupStatusImpl(
        new BackupIdentifierImpl(1, partitionId, backupId),
        Optional.empty(),
        BackupStatusCode.FAILED,
        Optional.of("failed"),
        Optional.empty(),
        Optional.empty());
  }

  private void stubNoBackupExists() {
    when(backupStore.list(any(BackupIdentifierWildcard.class)))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
  }

  private void stubBackupExists(final int partitionId, final long backupId) {
    final var pattern =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.of(partitionId), CheckpointPattern.of(backupId));
    final var status =
        new BackupStatusImpl(
            new BackupIdentifierImpl(0, partitionId, backupId),
            Optional.empty(),
            BackupStatusCode.COMPLETED,
            Optional.empty(),
            Optional.empty(),
            Optional.empty());
    when(backupStore.list(pattern)).thenReturn(CompletableFuture.completedFuture(List.of(status)));
  }

  private void stubBackupMissing(final int partitionId, final long backupId) {
    final var pattern =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.of(partitionId), CheckpointPattern.of(backupId));
    when(backupStore.list(pattern)).thenReturn(CompletableFuture.completedFuture(List.of()));
  }

  private static byte[] serialize(final BackupMetadata metadata) {
    try {
      return MAPPER.writeValueAsBytes(metadata);
    } catch (final JsonProcessingException e) {
      throw new RuntimeException(e);
    }
  }

  private static RestoreRequest rdbmsRequest() {
    return rdbmsRequest("rdbms");
  }

  private static RestoreRequest rdbmsRequest(final String databaseType) {
    return rdbmsRequest(databaseType, false);
  }

  private static RestoreRequest rdbmsRequest(final String databaseType, final boolean dryRun) {
    return new RestoreRequest(
        "default",
        new TenantRestoreArguments(
            new RestoreParameters(List.of(), null, null), databaseType, false),
        dryRun);
  }

  private static BackupMetadata singleCheckpointMetadata(final int partitionId) {
    return singleCheckpointMetadata(partitionId, 1L);
  }

  private static BackupMetadata singleCheckpointMetadata(
      final int partitionId, final long checkpointId) {
    final var checkpoint =
        new CheckpointEntry(
            checkpointId,
            CHECKPOINT_POSITION,
            CHECKPOINT_TIMESTAMP,
            CheckpointType.SCHEDULED_BACKUP,
            OptionalLong.of(1L));
    return new BackupMetadata(
        BackupMetadata.VERSION,
        partitionId,
        CHECKPOINT_TIMESTAMP,
        List.of(checkpoint),
        List.of(new RangeEntry(checkpointId, checkpointId)));
  }

  /** The partition restored from {@link #singleCheckpointMetadata}, up to its one checkpoint. */
  private static PartitionRestore toSingleCheckpoint(final long backupId) {
    return new PartitionRestore(
        new TreeSet<>(List.of(backupId)), OptionalLong.of(CHECKPOINT_POSITION));
  }

  @Nested
  final class RdbmsBackupResolution {

    @Test
    void shouldValidateWhenSinglePartitionHasBackup() {
      // given
      stubMetadata(1, singleCheckpointMetadata(1));
      stubBackupPartitionCount(1L, 1);
      final var validator = new RestoreValidator(1, backupStore, EXPORTED_POSITIONS);
      final var request = rdbmsRequest();

      // when
      final var result = validator.validate(request);

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L)), false);
    }

    @Test
    void shouldValidateWhenAllPartitionsShareCommonCheckpoint() {
      // given
      stubMetadata(1, singleCheckpointMetadata(1));
      stubMetadata(2, singleCheckpointMetadata(2));
      stubMetadata(3, singleCheckpointMetadata(3));
      stubBackupPartitionCount(1L, 3);
      final var validator = new RestoreValidator(3, backupStore, EXPORTED_POSITIONS);
      final var request = rdbmsRequest();

      // when
      final var result = validator.validate(request);

      // then
      assertValid(
          result,
          Map.of(1, toSingleCheckpoint(1L), 2, toSingleCheckpoint(1L), 3, toSingleCheckpoint(1L)),
          false);
    }

    @Test
    void shouldResolveWhenFromIsProvidedAloneForContinuousBackups() {
      // given - with a single checkpoint, the exported position must match its checkpoint
      // position exactly: the range lookup requires it not be after the checkpoint, and trimming
      // by `from` requires it not be before
      stubMetadata(1, singleCheckpointMetadata(1));
      final IntFunction<Long> exportedPositionSupplier = partitionId -> 100L;
      stubBackupPartitionCount(1L, 1);
      final var validator = new RestoreValidator(1, backupStore, exportedPositionSupplier);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(List.of(), CHECKPOINT_TIMESTAMP.toString(), null),
                  "rdbms",
                  true),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L)), false);
    }

    @Test
    void shouldResolveWhenToIsProvidedAloneForContinuousBackups() {
      // given
      stubMetadata(1, singleCheckpointMetadata(1));
      final IntFunction<Long> exportedPositionSupplier = partitionId -> 100L;
      stubBackupPartitionCount(1L, 1);
      final var validator = new RestoreValidator(1, backupStore, exportedPositionSupplier);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(List.of(), null, CHECKPOINT_TIMESTAMP.toString()),
                  "rdbms",
                  true),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L)), false);
    }

    @Test
    void shouldResolveWhenFromAndToAreBothProvided() {
      // given
      stubMetadata(1, singleCheckpointMetadata(1));
      final IntFunction<Long> exportedPositionSupplier = partitionId -> 100L;
      stubBackupPartitionCount(1L, 1);
      final var validator = new RestoreValidator(1, backupStore, exportedPositionSupplier);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(
                      List.of(),
                      CHECKPOINT_TIMESTAMP.toString(),
                      CHECKPOINT_TIMESTAMP.plusSeconds(3600).toString()),
                  "rdbms",
                  true),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L)), false);
    }

    @Test
    void shouldValidateForNoneDatabaseType() {
      // given - "none" storage still tracks exported positions in this scenario
      stubMetadata(1, singleCheckpointMetadata(1));
      stubBackupPartitionCount(1L, 1);
      final var validator = new RestoreValidator(1, backupStore, EXPORTED_POSITIONS);
      final var request = rdbmsRequest("none");

      // when
      final var result = validator.validate(request);

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L)), false);
    }

    @Test
    void shouldFailWhenNoFromIsGivenAndNoExportedPositionsAreTracked() {
      // given - matches RestoreManager: without an exported-position supplier, `from` is required
      // to resolve a restore point; there is no backup-store-wide notion of "the latest backup".
      final var validator = new RestoreValidator(1, backupStore, null);
      final var request = rdbmsRequest("none");

      // when
      final var result = validator.validate(request);

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining(
              "no backupId was specified and no exported-position data is available");
      verifyNoInteractions(backupStore);
    }

    @Test
    void shouldResolveTimeRangeWithoutExportedPositions() {
      // given - no secondary storage, so the configured partitions are restored from the backups
      // in the time range alone
      stubMetadata(1, singleCheckpointMetadata(1));
      stubMetadata(2, singleCheckpointMetadata(2));
      stubBackupPartitionCount(1L, 2);
      final var validator = new RestoreValidator(2, backupStore, null);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(
                      List.of(),
                      CHECKPOINT_TIMESTAMP.toString(),
                      CHECKPOINT_TIMESTAMP.plusSeconds(3600).toString()),
                  "none",
                  true),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L), 2, toSingleCheckpoint(1L)), false);
    }

    @Test
    void shouldRejectTimeRangeWithoutFromWhenNoExportedPositionsAreTracked() {
      // given - without exported positions, nothing but `from` picks the range to restore from
      final var validator = new RestoreValidator(1, backupStore, null);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(List.of(), null, CHECKPOINT_TIMESTAMP.toString()),
                  "none",
                  true),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage(
              "Cannot resolve a restore point: from is required for a time range restore when no "
                  + "exported-position data is available.");
      verifyNoInteractions(backupStore);
    }

    @Test
    void shouldPropagateDryRunFlagToResolvedRequest() {
      // given
      stubMetadata(1, singleCheckpointMetadata(1));
      stubBackupPartitionCount(1L, 1);
      final var validator = new RestoreValidator(1, backupStore, EXPORTED_POSITIONS);
      final var request = rdbmsRequest("rdbms", true);

      // when
      final var result = validator.validate(request);

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L)), true);
    }

    @Test
    void shouldFailWhenNoCommonCheckpointExistsAcrossPartitions() {
      // given - partition 2 only has a checkpoint that partition 1 does not have
      stubMetadata(1, singleCheckpointMetadata(1, 1L));
      stubMetadata(2, singleCheckpointMetadata(2, 2L));
      stubBackupPartitionCount(1L, 2);
      final var validator = new RestoreValidator(2, backupStore, EXPORTED_POSITIONS);

      // when
      final var result = validator.validate(rdbmsRequest());

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Could not find common checkpoint across partitions");
    }

    @Test
    void shouldFailWhenBackupMetadataIsMissingForAPartition() {
      // given
      when(backupStore.loadBackupMetadata(1))
          .thenReturn(CompletableFuture.completedFuture(Optional.empty()));
      stubBackupPartitionCount(1L, 1);
      final var validator = new RestoreValidator(1, backupStore, EXPORTED_POSITIONS);

      // when / then
      final var result = validator.validate(rdbmsRequest());
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("No backup metadata found for partition(s): [1]");
    }

    @Test
    void shouldCollectAllPartitionsMissingBackupMetadata() {
      // given - partitions 1 and 3 have no metadata, only partition 2 does; the error should
      // report every missing partition, not just the first one encountered
      when(backupStore.loadBackupMetadata(1))
          .thenReturn(CompletableFuture.completedFuture(Optional.empty()));
      stubMetadata(2, singleCheckpointMetadata(2));
      when(backupStore.loadBackupMetadata(3))
          .thenReturn(CompletableFuture.completedFuture(Optional.empty()));
      stubBackupPartitionCount(1L, 3);
      final var validator = new RestoreValidator(3, backupStore, EXPORTED_POSITIONS);

      // when
      final var result = validator.validate(rdbmsRequest());

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("No backup metadata found for partition(s): [1, 3]");
    }

    @Test
    void shouldFailWhenExportedPositionIsMissingForAPartition() {
      // given
      stubMetadata(1, singleCheckpointMetadata(1));
      final IntFunction<Long> exportedPositionSupplier = partitionId -> null;
      stubBackupPartitionCount(1L, 1);
      final var validator = new RestoreValidator(1, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequest());

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("No exported position found for partition 1 in RDBMS");
    }

    @Test
    void shouldValidateWhenExportedPositionIsCoveredByBackup() {
      // given
      stubMetadata(1, singleCheckpointMetadata(1));
      final IntFunction<Long> exportedPositionSupplier = partitionId -> 50L;
      stubBackupPartitionCount(1L, 1);
      final var validator = new RestoreValidator(1, backupStore, exportedPositionSupplier);
      final var request = rdbmsRequest();

      // when
      final var result = validator.validate(request);

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L)), false);
    }

    @Test
    void shouldResolveSameBackupIdsForEveryPartitionWhenBackupIdsAreExplicit() {
      // given - no range metadata (e.g. continuous backups disabled), only an ad-hoc backup taken
      stubBackupExists(42L, 3);
      final var validator = new RestoreValidator(3, backupStore, null);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(List.of(42L), null, null), "rdbms", false),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertValid(
          result,
          Map.of(
              1,
              PartitionRestore.ofBackups(42L),
              2,
              PartitionRestore.ofBackups(42L),
              3,
              PartitionRestore.ofBackups(42L)),
          false);
    }

    @Test
    void shouldFailWhenExplicitBackupIdDoesNotExistOnAPartition() {
      // given
      stubNoBackupExists();
      final var validator = new RestoreValidator(2, backupStore, null);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(List.of(42L), null, null), "rdbms", false),
              false);

      // when / then
      final var result = validator.validate(request);
      assertThat(assertInvalid(result))
          .isInstanceOf(NoSuchElementException.class)
          .hasMessage("No completed backup found with backup id 42");
    }

    @Test
    void shouldRestoreEveryPartitionToTheResolvedMarker() {
      // given - marker 15 is the latest checkpoint common to both partitions, as backup 20 was
      // never confirmed on partition 2 and backup 25 never on partition 1
      stubMetadata(
          1,
          metadataOf(
              1,
              List.of(backupEntry(10, 100, 1), markerEntry(15, 150), backupEntry(20, 200, 101))));
      stubMetadata(
          2,
          metadataOf(
              2, List.of(backupEntry(10, 80, 1), markerEntry(15, 130), backupEntry(25, 260, 81))));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 2);
      stubBackupPartitionCount(25L, 2);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId == 1 ? 120L : 110L;
      final var validator = new RestoreValidator(2, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequest());

      // then - each partition ends at its own position of the marker, not at its last backup
      assertValid(
          result,
          Map.of(
              1, new PartitionRestore(new TreeSet<>(List.of(10L, 20L)), OptionalLong.of(150L)),
              2, new PartitionRestore(new TreeSet<>(List.of(10L, 25L)), OptionalLong.of(130L))),
          false);
    }

    private static BackupMetadata metadataOf(
        final int partitionId, final List<CheckpointEntry> checkpoints) {
      return new BackupMetadata(
          BackupMetadata.VERSION,
          partitionId,
          CHECKPOINT_TIMESTAMP,
          checkpoints,
          List.of(
              new RangeEntry(
                  checkpoints.getFirst().checkpointId(), checkpoints.getLast().checkpointId())));
    }

    private static CheckpointEntry backupEntry(
        final long checkpointId, final long checkpointPosition, final long firstLogPosition) {
      return new CheckpointEntry(
          checkpointId,
          checkpointPosition,
          CHECKPOINT_TIMESTAMP.plusSeconds(checkpointId),
          CheckpointType.SCHEDULED_BACKUP,
          OptionalLong.of(firstLogPosition));
    }

    private static CheckpointEntry markerEntry(
        final long checkpointId, final long checkpointPosition, final int numberOfPartitions) {
      return new CheckpointEntry(
          checkpointId,
          checkpointPosition,
          CHECKPOINT_TIMESTAMP.plusSeconds(checkpointId),
          CheckpointType.MARKER,
          OptionalLong.empty(),
          Optional.empty(),
          OptionalInt.of(numberOfPartitions));
    }

    /** A marker that did not record its partitions. */
    private static CheckpointEntry markerEntry(
        final long checkpointId, final long checkpointPosition) {
      return new CheckpointEntry(
          checkpointId,
          checkpointPosition,
          CHECKPOINT_TIMESTAMP.plusSeconds(checkpointId),
          CheckpointType.MARKER,
          OptionalLong.empty());
    }
  }

  @Nested
  final class NonRdbmsDatabaseTypes {

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldBroadcastExplicitBackupIdToAllPartitions(final String databaseType) {
      // given
      stubBackupPartitionCount(1L, 2);
      stubBackupExists(1, 1L);
      stubBackupExists(2, 1L);
      final var validator = new RestoreValidator(2, backupStore, null);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(List.of(1L), null, null), databaseType, false),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertValid(
          result,
          Map.of(1, PartitionRestore.ofBackups(1L), 2, PartitionRestore.ofBackups(1L)),
          false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldRejectMultipleBackupIdsWithoutQueryingBackupStore(final String databaseType) {
      // given
      final var validator = new RestoreValidator(2, backupStore, null);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(List.of(1L, 2L), null, null), databaseType, false),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertThat(assertInvalid(result))
          .hasMessage("Cannot restore from multiple backups against database type " + databaseType);
      verifyNoInteractions(backupStore);
    }

    @Test
    void shouldRejectWhenBackupIsMissingForAPartition() {
      // given - partition 2 has no completed backup for the requested id
      stubBackupPartitionCount(1L, 2);
      stubBackupExists(1, 1L);
      stubBackupMissing(2, 1L);
      final var validator = new RestoreValidator(2, backupStore, null);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(List.of(1L), null, null), "elasticsearch", false),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertThat(assertInvalid(result))
          .hasMessage("No completed backup found for partition 2 with backup id 1");
    }
  }

  @Nested
  final class PartitionCountFromBackup {

    @Test
    void shouldRestoreOnlyThePartitionsOfTheBackupWhenTheBackupIdIsExplicit() {
      // given - the group holds 3 partitions, but the backup was taken with 2
      stubBackupPartitionCount(7L, 2);
      stubBackupExists(1, 7L);
      stubBackupExists(2, 7L);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result = validator.validate(elasticsearchRequest(7L));

      // then
      assertValid(
          result,
          Map.of(1, PartitionRestore.ofBackups(7L), 2, PartitionRestore.ofBackups(7L)),
          false);
    }

    @Test
    void shouldRejectABackupWithMorePartitionsThanTheGroup() {
      // given - no broker holds partition 3, so nothing could restore it
      stubBackupPartitionCount(7L, 3);
      final var validator = new RestoreValidator(2, backupStore, null);

      // when
      final var result = validator.validate(elasticsearchRequest(7L));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("it has 3 partitions, but the partition group only has 2");
    }

    @Test
    void shouldRestoreOnlyThePartitionsTheRdbmsHoldsForATimeRange() {
      // given - the group holds 3 partitions, but the RDBMS only holds exported positions for 2,
      // the partitions of the backup to restore. Partition 3's metadata is not stubbed, so the
      // validator must not look it up.
      stubMetadata(1, singleCheckpointMetadata(1));
      stubMetadata(2, singleCheckpointMetadata(2));
      stubBackupPartitionCount(1L, 2);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId <= 2 ? 50L : null;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequest());

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L), 2, toSingleCheckpoint(1L)), false);
    }

    @Test
    void shouldRejectATimeRangeWhoseBackupHasMorePartitionsThanTheGroupWithoutExportedPositions() {
      // given - no broker holds partition 3, so nothing could restore it
      stubMetadata(1, singleCheckpointMetadata(1));
      stubBackupPartitionCount(1L, 3);
      final var validator = new RestoreValidator(2, backupStore, null);

      // when
      final var result = validator.validate(noSecondaryStorageTimeRangeRequest());

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("it has 3 partitions, but the partition group only has 2");
    }

    @Test
    void shouldRestoreOnlyThePartitionsOfTheBackupForATimeRangeWithoutExportedPositions() {
      // given - the group holds 3 partitions, but the backup was taken with 2, before a scale up.
      // Partition 3's metadata is not stubbed, so the validator must not look it up.
      stubMetadata(1, singleCheckpointMetadata(1));
      stubMetadata(2, singleCheckpointMetadata(2));
      stubBackupPartitionCount(1L, 2);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result = validator.validate(noSecondaryStorageTimeRangeRequest());

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L), 2, toSingleCheckpoint(1L)), false);
    }

    @Test
    void shouldRestoreThePartitionsOfTheLastBackupIdWithoutExportedPositions() {
      // given - the group holds 3 partitions, but the last of the backups was taken with 2
      stubBackupPartitionCount(7L, 2);
      stubBackupExists(1, 5L);
      stubBackupExists(1, 7L);
      stubBackupExists(2, 5L);
      stubBackupExists(2, 7L);
      final var validator = new RestoreValidator(3, backupStore, null);
      final var request =
          new RestoreRequest(
              "default",
              new TenantRestoreArguments(
                  new RestoreParameters(List.of(5L, 7L), null, null), "none", false),
              false);

      // when
      final var result = validator.validate(request);

      // then
      assertValid(
          result,
          Map.of(1, PartitionRestore.ofBackups(5L, 7L), 2, PartitionRestore.ofBackups(5L, 7L)),
          false);
    }

    @Test
    void shouldRestoreATimeRangeWhosePartitionsEndOnDifferentBackupsWithoutExportedPositions() {
      // given - marker 15 is the common checkpoint, so each partition ends on its own backup
      // after it, both taken with the 2 partitions of the backups
      stubMetadata(1, markerBetweenBackups(1, 20));
      stubMetadata(2, markerBetweenBackups(2, 25));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 2);
      stubBackupPartitionCount(25L, 2);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(CHECKPOINT_TIMESTAMP.plusSeconds(10)));

      // then
      assertValid(
          result,
          Map.of(
              1, new PartitionRestore(new TreeSet<>(List.of(10L, 20L)), OptionalLong.of(150L)),
              2, new PartitionRestore(new TreeSet<>(List.of(10L, 25L)), OptionalLong.of(150L))),
          false);
    }

    @Test
    void shouldRejectATimeRangeWhosePartitionsLastBackupsDisagreeWithoutExportedPositions() {
      // given - partition 2 ends on a backup taken after a scale up to 3 partitions, while
      // partition 1's last backup, which decides the partitions to restore, holds 2
      stubMetadata(1, markerBetweenBackups(1, 20));
      stubMetadata(2, markerBetweenBackups(2, 25));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 2);
      stubBackupPartitionCount(25L, 3);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(CHECKPOINT_TIMESTAMP.plusSeconds(10)));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Cannot restore: backup 25 was taken with 3 partitions, but 2 partitions are expected");
    }

    @Test
    void
        shouldRestoreATimeRangeBeforeABackupThatFailedOnAnotherPartitionWithoutExportedPositions() {
      // given - backup 30 was taken after a scale up to 3 partitions but failed on partition 2, so
      // partitions 1 and 2 can only be restored together up to backup 20, which holds 2 partitions
      stubMetadata(
          1,
          RdbmsBackupResolution.metadataOf(
              1, List.of(backupEntry(10), backupEntry(20), backupEntry(30))));
      stubMetadata(
          2, RdbmsBackupResolution.metadataOf(2, List.of(backupEntry(10), backupEntry(20))));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 2);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(CHECKPOINT_TIMESTAMP.plusSeconds(10)));

      // then
      final var restore =
          new PartitionRestore(new TreeSet<>(List.of(10L, 20L)), OptionalLong.of(200L));
      assertValid(result, Map.of(1, restore, 2, restore), false);
    }

    @Test
    void shouldRejectATimeRangeSpanningAScaleUpWithoutExportedPositions() {
      // given - the range starts at backup 10, taken with 2 partitions, and ends at backup 20,
      // taken after a scale up to 3
      stubMetadata(
          1, RdbmsBackupResolution.metadataOf(1, List.of(backupEntry(10), backupEntry(20))));
      stubMetadata(
          2, RdbmsBackupResolution.metadataOf(2, List.of(backupEntry(10), backupEntry(20))));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 3);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(CHECKPOINT_TIMESTAMP.plusSeconds(10)));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Cannot restore: backup 20 was taken with 3 partitions, but 2 partitions are expected");
    }

    @Test
    void shouldRejectATimeRangeWhoseEarlierBackupFailedOnAPartitionWithoutExportedPositions() {
      // given - both partitions restore from backup 10 and continue to backup 20, but backup 10
      // failed on partition 2 although its metadata recorded it
      stubMetadata(
          1, RdbmsBackupResolution.metadataOf(1, List.of(backupEntry(10), backupEntry(20))));
      stubMetadata(
          2, RdbmsBackupResolution.metadataOf(2, List.of(backupEntry(10), backupEntry(20))));
      stubBackupStatuses(10L, List.of(completedBackup(1, 10L, 2), failedBackup(2, 10L)));
      stubBackupPartitionCount(20L, 2);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(CHECKPOINT_TIMESTAMP.plusSeconds(10)));

      // then - the restore would only miss it after wiping the partitions
      assertThat(assertInvalid(result))
          .isInstanceOf(NoSuchElementException.class)
          .hasMessage("No completed backup found for partition(s) [2] with backup id 10");
    }

    @Test
    void shouldRejectATimeRangeWhoseBackupRecordsDifferentPartitionCountsOnItsPartitions() {
      // given - partition 1's descriptor of backup 1 records 2 partitions, partition 2's records 3
      stubMetadata(1, singleCheckpointMetadata(1));
      stubMetadata(2, singleCheckpointMetadata(2));
      stubMetadata(3, singleCheckpointMetadata(3));
      stubBackupStatuses(1L, List.of(completedBackup(1, 1L, 2), completedBackup(2, 1L, 3)));
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result = validator.validate(noSecondaryStorageTimeRangeRequest());

      // then - the backup cannot tell which partitions to restore
      assertThat(assertInvalid(result))
          .isInstanceOfSatisfying(
              RestoreFailure.class,
              failure -> assertThat(failure.reason()).isEqualTo(Reason.BACKUPS_INCONSISTENT))
          .hasMessage(
              "Cannot restore: backup 1 was taken with 2 partitions on partition 1, but with 3 on partition 2");
    }

    @Test
    void shouldRejectBackupsWithAnotherPartitionCountThanTheExportedPositions() {
      // given - the RDBMS holds exported positions for 2 partitions, but the backups were taken
      // with 3: the database was not restored to the point of the backups
      stubMetadata(1, singleCheckpointMetadata(1));
      stubMetadata(2, singleCheckpointMetadata(2));
      stubBackupPartitionCount(1L, 3);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId <= 2 ? 50L : null;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequest());

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Cannot restore: backup 1 was taken with 3 partitions, but 2 partitions are expected");
    }

    @Test
    void shouldRejectBackupIdsWithAnotherPartitionCountThanTheExportedPositions() {
      // given - the RDBMS holds exported positions for 3 partitions, but the backup was taken with
      // 2: the database was not rolled back to the backup
      stubBackupPartitionCount(1L, 2);
      final IntFunction<Long> exportedPositionSupplier = partitionId -> 50L;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequestWithBackupIds(1L));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Cannot restore: backup 1 was taken with 2 partitions, but 3 partitions are expected");
    }

    @Test
    void shouldRestoreTheBackupIdsPartitionsWhenTheExportedPositionsAgree() {
      // given - a rollback of a scale up from 3 to 2 partitions, with the RDBMS rolled back too
      stubBackupPartitionCount(1L, 2);
      stubBackupExists(1, 1L);
      stubBackupExists(2, 1L);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId <= 2 ? 50L : null;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequestWithBackupIds(1L));

      // then
      assertValid(
          result,
          Map.of(1, PartitionRestore.ofBackups(1L), 2, PartitionRestore.ofBackups(1L)),
          false);
    }

    @Test
    void shouldRestoreTheBackupIdsPartitionsIntoADatabaseWithoutExportedPositions() {
      // given - an empty RDBMS: nothing to agree with, so the backup alone decides
      stubBackupPartitionCount(1L, 2);
      stubBackupExists(1, 1L);
      stubBackupExists(2, 1L);
      final IntFunction<Long> exportedPositionSupplier = partitionId -> null;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequestWithBackupIds(1L));

      // then
      assertValid(
          result,
          Map.of(1, PartitionRestore.ofBackups(1L), 2, PartitionRestore.ofBackups(1L)),
          false);
    }

    @Test
    void shouldRestoreTheBackupIdsPartitionsWhenTheExportedPositionsCannotBeRead() {
      // given - an RDBMS without its schema yet, which only the restore creates
      stubBackupPartitionCount(1L, 2);
      stubBackupExists(1, 1L);
      stubBackupExists(2, 1L);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> {
            throw new IllegalArgumentException("Table EXPORTER_POSITION not found");
          };
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequestWithBackupIds(1L));

      // then
      assertValid(
          result,
          Map.of(1, PartitionRestore.ofBackups(1L), 2, PartitionRestore.ofBackups(1L)),
          false);
    }

    @Test
    void shouldCheckTheLastBackupOfEveryPartitionAgainstTheExportedPositions() {
      // given - partitions whose last backups differ, one of them taken with another partition
      // count than the exported positions
      stubBackupPartitionCount(5L, 2);
      stubBackupPartitionCount(6L, 3);
      final var restorableBackups =
          new RestorableBackups(5L, Map.of(1, lastBackupAt(5L), 2, lastBackupAt(6L)));
      final var validator = new RestoreValidator(3, backupStore, null);

      // when / then
      assertThatThrownBy(() -> validator.verifyRequiredBackups(restorableBackups, 2))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Cannot restore: backup 6 was taken with 3 partitions, but 2 partitions are expected");
    }

    @Test
    void shouldRestoreATimeRangeToAMarkerBeforeAScaleUpWhoseBackupWasTakenAfterIt() {
      // given - the RDBMS was rolled back to marker 15, taken with 2 partitions. Backup 20, which
      // holds the log up to the marker, was taken after a scale up to 3 partitions.
      stubMetadata(1, markerBetweenBackups(1, 20, 2));
      stubMetadata(2, markerBetweenBackups(2, 20, 2));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 3);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId <= 2 ? 120L : null;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsTimeRangeRequestTo(markerTimestamp()));

      // then - both partitions end at the marker, before the scale up, so partition 3 is not
      // restored
      final var restore =
          new PartitionRestore(new TreeSet<>(List.of(10L, 20L)), OptionalLong.of(150L));
      assertValid(result, Map.of(1, restore, 2, restore), false);
    }

    @Test
    void shouldRestoreTheLatestMarkerBeforeAScaleUpWhoseBackupsWereTakenAfterIt() {
      // given - marker 15 is the latest checkpoint common to both partitions, as backup 20 was
      // never confirmed on partition 2 and backup 25 never on partition 1. Both backups were taken
      // after a scale up to 3 partitions, while the RDBMS was rolled back to 2.
      stubMetadata(1, markerBetweenBackups(1, 20, 2));
      stubMetadata(2, markerBetweenBackups(2, 25, 2));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 3);
      stubBackupPartitionCount(25L, 3);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId <= 2 ? 120L : null;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequest());

      // then
      assertValid(
          result,
          Map.of(
              1, new PartitionRestore(new TreeSet<>(List.of(10L, 20L)), OptionalLong.of(150L)),
              2, new PartitionRestore(new TreeSet<>(List.of(10L, 25L)), OptionalLong.of(150L))),
          false);
    }

    @Test
    void shouldRestoreATimeRangeToAMarkerBeforeAScaleUpWithoutExportedPositions() {
      // given - marker 15 was taken with the 2 partitions of backup 10. Partition 2 takes its log
      // up to the marker from backup 25, taken after a scale up to 3 partitions.
      stubMetadata(1, markerBetweenBackups(1, 20, 2));
      stubMetadata(2, markerBetweenBackups(2, 25, 2));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 2);
      stubBackupPartitionCount(25L, 3);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(CHECKPOINT_TIMESTAMP.plusSeconds(10)));

      // then
      assertValid(
          result,
          Map.of(
              1, new PartitionRestore(new TreeSet<>(List.of(10L, 20L)), OptionalLong.of(150L)),
              2, new PartitionRestore(new TreeSet<>(List.of(10L, 25L)), OptionalLong.of(150L))),
          false);
    }

    @Test
    void shouldRejectABackupBeforeTheMarkerWithMorePartitionsThanTheMarker() {
      // given - backup 10, which the restore starts from, was taken with 3 partitions, but marker
      // 15 after it records 2, so the snapshot has a partition no restored partition can hold. The
      // standalone restore rejects it only after it wiped the partitions.
      stubMetadata(1, markerBetweenBackups(1, 20, 2));
      stubMetadata(2, markerBetweenBackups(2, 20, 2));
      stubBackupPartitionCount(10L, 3);
      stubBackupPartitionCount(20L, 3);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(
                  CHECKPOINT_TIMESTAMP.plusSeconds(10), markerTimestamp()));

      // then
      assertThat(result.isLeft()).isTrue();
      assertThat(result.getLeft())
          .isInstanceOfSatisfying(
              RestoreFailure.class,
              failure -> assertThat(failure.reason()).isEqualTo(Reason.BACKUPS_INCONSISTENT))
          .hasStackTraceContaining(
              "backup 10, taken before the restored checkpoint, was taken with 3 partitions, but 2 partitions are expected");
    }

    @Test
    void shouldRejectATimeRangeToAMarkerWithMorePartitionsThanTheGroup() {
      // given - marker 15 was taken with 3 partitions, but the group only holds 2, e.g. after an
      // earlier restore to before a scale up
      stubMetadata(1, markerBetweenBackups(1, 20, 3));
      final var validator = new RestoreValidator(2, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(
                  CHECKPOINT_TIMESTAMP.plusSeconds(10), markerTimestamp()));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage(
              "Cannot restore checkpoint 15: it has 3 partitions, but the partition group only has 2");
    }

    @Test
    void shouldRestoreAMarkerOnlyPartition1RecordedThePartitionsOfWithoutExportedPositions() {
      // given - partition 2 created marker 15 without recording its partitions, e.g. on a broker
      // not yet updated during a rolling update, so its last backup's descriptor decides for it
      stubMetadata(1, markerBetweenBackups(1, 20, 2));
      stubMetadata(2, markerBetweenBackups(2, 20));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 2);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(
                  CHECKPOINT_TIMESTAMP.plusSeconds(10), markerTimestamp()));

      // then
      final var restore =
          new PartitionRestore(new TreeSet<>(List.of(10L, 20L)), OptionalLong.of(150L));
      assertValid(result, Map.of(1, restore, 2, restore), false);
    }

    @Test
    void shouldRejectAMarkerOnlyPartition1RecordedThePartitionsOfWithoutExportedPositions() {
      // given - partition 1 recorded 2 partitions for marker 15, but partition 2 recorded none,
      // and its backup 25, which holds the log up to the marker, was taken with 3
      stubMetadata(1, markerBetweenBackups(1, 20, 2));
      stubMetadata(2, markerBetweenBackups(2, 25));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 2);
      stubBackupPartitionCount(25L, 3);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when
      final var result =
          validator.validate(
              noSecondaryStorageTimeRangeRequest(
                  CHECKPOINT_TIMESTAMP.plusSeconds(10), markerTimestamp()));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Cannot restore: backup 25 was taken with 3 partitions, but 2 partitions are expected");
    }

    @Test
    void shouldRejectAMarkerTakenAfterAScaleUpWhenTheRdbmsHoldsFewerPartitions() {
      // given - marker 15 was taken with 3 partitions, after the scale up, but the RDBMS only
      // holds exported positions for 2
      stubMetadata(1, markerBetweenBackups(1, 20, 3));
      stubMetadata(2, markerBetweenBackups(2, 20, 3));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 3);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId <= 2 ? 120L : null;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsTimeRangeRequestTo(markerTimestamp()));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Cannot restore: checkpoint 15 was taken with 3 partitions, but 2 partitions are expected");
    }

    @Test
    void shouldRestoreAMarkerAfterAScaleUpFromABackupTakenBeforeIt() {
      // given - after a scale up from 2 to 3 partitions, backup 18 was only confirmed on the new
      // partition 3. Partitions 1 and 2 restore marker 19 from backup 10, taken with 2 partitions.
      final var marker = RdbmsBackupResolution.markerEntry(19, 150, 3);
      stubMetadata(1, scaledUpBeforeMarker(1, marker));
      stubMetadata(2, scaledUpBeforeMarker(2, marker));
      stubMetadata(
          3,
          RdbmsBackupResolution.metadataOf(
              3,
              List.of(
                  RdbmsBackupResolution.backupEntry(18, 50, 1),
                  RdbmsBackupResolution.markerEntry(19, 60, 3),
                  RdbmsBackupResolution.backupEntry(20, 70, 51))));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(18L, 3);
      stubBackupPartitionCount(20L, 3);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId == 3 ? 55L : 120L;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result =
          validator.validate(rdbmsTimeRangeRequestTo(CHECKPOINT_TIMESTAMP.plusSeconds(19)));

      // then
      final var restore =
          new PartitionRestore(new TreeSet<>(List.of(10L, 20L)), OptionalLong.of(150L));
      assertValid(
          result,
          Map.of(
              1,
              restore,
              2,
              restore,
              3,
              new PartitionRestore(new TreeSet<>(List.of(18L, 20L)), OptionalLong.of(60L))),
          false);
    }

    @Test
    void shouldRejectAMarkerWithoutPartitionCountWhoseBackupWasTakenAfterAScaleUp() {
      // given - marker 15 did not record its partitions: it was created while scaling, or before
      // they were tracked. Only backup 20 tells them then, and it was taken with 3.
      stubMetadata(1, markerBetweenBackups(1, 20));
      stubMetadata(2, markerBetweenBackups(2, 20));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 3);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId <= 2 ? 120L : null;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsTimeRangeRequestTo(markerTimestamp()));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Cannot restore: backup 20 was taken with 3 partitions, but 2 partitions are expected");
    }

    @Test
    void shouldRejectAMarkerOnePartitionDidNotRecordThePartitionCountOf() {
      // given - partition 2 created marker 15 while it was scaling, so it recorded no partitions,
      // and its backup 20 was taken with 3
      stubMetadata(1, markerBetweenBackups(1, 20, 2));
      stubMetadata(2, markerBetweenBackups(2, 20));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 3);
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId <= 2 ? 120L : null;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsTimeRangeRequestTo(markerTimestamp()));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Cannot restore: backup 20 was taken with 3 partitions, but 2 partitions are expected");
    }

    @Test
    void shouldAcceptEarlierBackupsTakenBeforeAScaleUp() {
      // given - partitions 1 and 2 restore from backup 10, taken with 2 partitions, and continue
      // to backup 20, taken with 3 after a scale up, from which partition 3 restores alone
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 3);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when / then - the restored partitions are those of the last backups
      assertThatCode(() -> validator.verifyRequiredBackups(scaledUpChain(), 3))
          .doesNotThrowAnyException();
    }

    @Test
    void shouldRejectAnEarlierBackupBeforeAScaleUpMissingOnAPartition() {
      // given - backup 10 failed on partition 2, which restores from it
      stubBackupStatuses(10L, List.of(completedBackup(1, 10L, 2), failedBackup(2, 10L)));
      stubBackupPartitionCount(20L, 3);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when / then
      assertThatThrownBy(() -> validator.verifyRequiredBackups(scaledUpChain(), 3))
          .isInstanceOf(NoSuchElementException.class)
          .hasMessage("No completed backup found for partition(s) [2] with backup id 10");
    }

    @Test
    void shouldRejectAnEarlierBackupBeforeAScaleUpWithDifferentPartitionCounts() {
      // given - partition 1's descriptor of backup 10 records 2 partitions, partition 2's 3
      stubBackupStatuses(10L, List.of(completedBackup(1, 10L, 2), completedBackup(2, 10L, 3)));
      stubBackupPartitionCount(20L, 3);
      final var validator = new RestoreValidator(3, backupStore, null);

      // when / then
      assertThatThrownBy(() -> validator.verifyRequiredBackups(scaledUpChain(), 3))
          .isInstanceOfSatisfying(
              RestoreFailure.class,
              failure -> assertThat(failure.reason()).isEqualTo(Reason.BACKUPS_INCONSISTENT))
          .hasMessage(
              "Cannot restore: backup 10 was taken with 2 partitions on partition 1, but with 3 on partition 2");
    }

    /**
     * Partitions 1 and 2 restore backups 10 and 20, partition 3, which a scale up between them
     * added, backup 20 alone.
     */
    private static RestorableBackups scaledUpChain() {
      return new RestorableBackups(
          20L,
          Map.of(
              1,
              PartitionRestore.ofBackups(10L, 20L),
              2,
              PartitionRestore.ofBackups(10L, 20L),
              3,
              PartitionRestore.ofBackups(20L)));
    }

    private static PartitionRestore lastBackupAt(final long checkpointId) {
      return PartitionRestore.ofBackups(checkpointId);
    }

    /** Backup 10, marker 15 and the given backup, which holds the log up to the marker. */
    private static BackupMetadata markerBetweenBackups(
        final int partitionId, final long lastBackup) {
      return RdbmsBackupResolution.metadataOf(
          partitionId,
          List.of(
              RdbmsBackupResolution.backupEntry(10, 100, 1),
              RdbmsBackupResolution.markerEntry(15, 150),
              RdbmsBackupResolution.backupEntry(lastBackup, 200, 101)));
    }

    /** The timestamp of marker 15 of {@link #markerBetweenBackups}. */
    private static Instant markerTimestamp() {
      return CHECKPOINT_TIMESTAMP.plusSeconds(15);
    }

    private static RestoreRequest rdbmsTimeRangeRequestTo(final Instant to) {
      return new RestoreRequest(
          "default",
          new TenantRestoreArguments(
              new RestoreParameters(List.of(), null, to.toString()), "rdbms", true),
          false);
    }

    /** Backup 10, marker 15 taken with the given partitions, and the given backup. */
    private static BackupMetadata markerBetweenBackups(
        final int partitionId, final long lastBackup, final int markerPartitionCount) {
      return RdbmsBackupResolution.metadataOf(
          partitionId,
          List.of(
              RdbmsBackupResolution.backupEntry(10, 100, 1),
              RdbmsBackupResolution.markerEntry(15, 150, markerPartitionCount),
              RdbmsBackupResolution.backupEntry(lastBackup, 200, 101)));
    }

    /** Backup 10, the given marker and backup 20, on a partition that missed backup 18. */
    private static BackupMetadata scaledUpBeforeMarker(
        final int partitionId, final CheckpointEntry marker) {
      return RdbmsBackupResolution.metadataOf(
          partitionId,
          List.of(
              RdbmsBackupResolution.backupEntry(10, 100, 1),
              marker,
              RdbmsBackupResolution.backupEntry(20, 200, 101)));
    }

    private static CheckpointEntry backupEntry(final long checkpointId) {
      return RdbmsBackupResolution.backupEntry(checkpointId, checkpointId * 10, 1);
    }

    private static RestoreRequest noSecondaryStorageTimeRangeRequest() {
      return noSecondaryStorageTimeRangeRequest(CHECKPOINT_TIMESTAMP);
    }

    private static RestoreRequest noSecondaryStorageTimeRangeRequest(final Instant from) {
      return noSecondaryStorageTimeRangeRequest(from, CHECKPOINT_TIMESTAMP.plusSeconds(3600));
    }

    private static RestoreRequest noSecondaryStorageTimeRangeRequest(
        final Instant from, final Instant to) {
      return new RestoreRequest(
          "default",
          new TenantRestoreArguments(
              new RestoreParameters(List.of(), from.toString(), to.toString()), "none", true),
          false);
    }

    private static RestoreRequest rdbmsRequestWithBackupIds(final long backupId) {
      return new RestoreRequest(
          "default",
          new TenantRestoreArguments(
              new RestoreParameters(List.of(backupId), null, null), "rdbms", false),
          false);
    }

    @Test
    void shouldRejectExportedPositionsWithAGap() {
      // given - positions for partitions 1 and 3 but not 2: the database is inconsistent, unlike
      // missing positions after the last partition it holds
      final IntFunction<Long> exportedPositionSupplier =
          partitionId -> partitionId == 2 ? null : 50L;
      final var validator = new RestoreValidator(3, backupStore, exportedPositionSupplier);

      // when
      final var result = validator.validate(rdbmsRequest());

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "The RDBMS holds an exported position for partition 3 but none for partition 2");
    }

    private static RestoreRequest elasticsearchRequest(final long backupId) {
      return new RestoreRequest(
          "default",
          new TenantRestoreArguments(
              new RestoreParameters(List.of(backupId), null, null), "elasticsearch", false),
          false);
    }
  }

  /**
   * Resolution that has to behave the same whichever secondary storage is configured. Each test
   * runs for every database type, with an exported-position supplier only where the restore app
   * wires one: for RDBMS, holding the positions of the backup's partitions.
   */
  @Nested
  final class EveryDatabaseType {

    private static RestoreValidator validatorFor(
        final String databaseType,
        final int groupPartitionCount,
        final int backupPartitionCount,
        final BackupStore backupStore) {
      final IntFunction<Long> exportedPositions =
          "rdbms".equals(databaseType)
              ? partitionId -> partitionId <= backupPartitionCount ? CHECKPOINT_POSITION : null
              : null;
      return new RestoreValidator(groupPartitionCount, backupStore, exportedPositions);
    }

    private static RestoreRequest backupIdsRequest(
        final String databaseType, final Long... backupIds) {
      return new RestoreRequest(
          "default",
          new TenantRestoreArguments(
              new RestoreParameters(List.of(backupIds), null, null), databaseType, false),
          false);
    }

    private static RestoreRequest timeRangeRequest(
        final String databaseType, final Instant from, final Instant to) {
      return new RestoreRequest(
          "default",
          new TenantRestoreArguments(
              new RestoreParameters(List.of(), from.toString(), to == null ? null : to.toString()),
              databaseType,
              true),
          false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms", "elasticsearch", "opensearch"})
    void shouldBroadcastAnExplicitBackupIdToEveryPartition(final String databaseType) {
      // given
      stubBackupPartitionCount(1L, 2);
      stubBackupExists(1, 1L);
      stubBackupExists(2, 1L);
      final var validator = validatorFor(databaseType, 2, 2, backupStore);

      // when
      final var result = validator.validate(backupIdsRequest(databaseType, 1L));

      // then
      assertValid(
          result,
          Map.of(1, PartitionRestore.ofBackups(1L), 2, PartitionRestore.ofBackups(1L)),
          false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms"})
    void shouldRestoreFromMultipleBackupIds(final String databaseType) {
      // given
      stubBackupPartitionCount(7L, 2);
      stubBackupExists(1, 5L);
      stubBackupExists(1, 7L);
      stubBackupExists(2, 5L);
      stubBackupExists(2, 7L);
      final var validator = validatorFor(databaseType, 2, 2, backupStore);

      // when
      final var result = validator.validate(backupIdsRequest(databaseType, 5L, 7L));

      // then
      assertValid(
          result,
          Map.of(1, PartitionRestore.ofBackups(5L, 7L), 2, PartitionRestore.ofBackups(5L, 7L)),
          false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms", "elasticsearch", "opensearch"})
    void shouldRestoreOnlyThePartitionsOfTheBackup(final String databaseType) {
      // given - the group holds 3 partitions, but the backup was taken with 2
      stubBackupPartitionCount(7L, 2);
      stubBackupExists(1, 7L);
      stubBackupExists(2, 7L);
      final var validator = validatorFor(databaseType, 3, 2, backupStore);

      // when
      final var result = validator.validate(backupIdsRequest(databaseType, 7L));

      // then
      assertValid(
          result,
          Map.of(1, PartitionRestore.ofBackups(7L), 2, PartitionRestore.ofBackups(7L)),
          false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms", "elasticsearch", "opensearch"})
    void shouldRejectABackupWithMorePartitionsThanTheGroup(final String databaseType) {
      // given - no broker holds partition 3, so nothing could restore it
      stubBackupPartitionCount(7L, 3);
      final var validator = validatorFor(databaseType, 2, 2, backupStore);

      // when
      final var result = validator.validate(backupIdsRequest(databaseType, 7L));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("it has 3 partitions, but the partition group only has 2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms", "elasticsearch", "opensearch"})
    void shouldRejectANonExistingBackupId(final String databaseType) {
      // given
      stubNoBackupExists();
      final var validator = validatorFor(databaseType, 2, 2, backupStore);

      // when
      final var result = validator.validate(backupIdsRequest(databaseType, 42L));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(NoSuchElementException.class)
          .hasMessage("No completed backup found with backup id 42");
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms", "elasticsearch", "opensearch"})
    void shouldRejectABackupIdMissingOnAPartition(final String databaseType) {
      // given - partition 2 has no completed backup for the requested id
      stubBackupPartitionCount(1L, 2);
      stubBackupExists(1, 1L);
      stubBackupMissing(2, 1L);
      final var validator = validatorFor(databaseType, 2, 2, backupStore);

      // when
      final var result = validator.validate(backupIdsRequest(databaseType, 1L));

      // then
      assertThat(assertInvalid(result))
          .hasMessage("No completed backup found for partition 2 with backup id 1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms"})
    void shouldResolveATimeRangeToTheCommonCheckpoint(final String databaseType) {
      // given
      stubMetadata(1, singleCheckpointMetadata(1));
      stubMetadata(2, singleCheckpointMetadata(2));
      stubBackupPartitionCount(1L, 2);
      final var validator = validatorFor(databaseType, 2, 2, backupStore);

      // when
      final var result =
          validator.validate(
              timeRangeRequest(
                  databaseType, CHECKPOINT_TIMESTAMP, CHECKPOINT_TIMESTAMP.plusSeconds(3600)));

      // then
      assertValid(result, Map.of(1, toSingleCheckpoint(1L), 2, toSingleCheckpoint(1L)), false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms"})
    void shouldRestoreEveryPartitionToTheResolvedMarker(final String databaseType) {
      // given - marker 15 is the latest checkpoint common to both partitions, as backup 20 was
      // never confirmed on partition 2 and backup 25 never on partition 1
      stubMetadata(
          1,
          RdbmsBackupResolution.metadataOf(
              1,
              List.of(
                  RdbmsBackupResolution.backupEntry(10, 100, 1),
                  RdbmsBackupResolution.markerEntry(15, 150),
                  RdbmsBackupResolution.backupEntry(20, 200, 101))));
      stubMetadata(
          2,
          RdbmsBackupResolution.metadataOf(
              2,
              List.of(
                  RdbmsBackupResolution.backupEntry(10, 80, 1),
                  RdbmsBackupResolution.markerEntry(15, 130),
                  RdbmsBackupResolution.backupEntry(25, 260, 81))));
      stubBackupPartitionCount(10L, 2);
      stubBackupPartitionCount(20L, 2);
      stubBackupPartitionCount(25L, 2);
      final var validator = validatorFor(databaseType, 2, 2, backupStore);
      final var request =
          "rdbms".equals(databaseType)
              ? rdbmsRequest()
              : timeRangeRequest(databaseType, CHECKPOINT_TIMESTAMP.plusSeconds(10), null);

      // when
      final var result = validator.validate(request);

      // then - each partition ends at its own position of the marker, not at its last backup
      assertValid(
          result,
          Map.of(
              1, new PartitionRestore(new TreeSet<>(List.of(10L, 20L)), OptionalLong.of(150L)),
              2, new PartitionRestore(new TreeSet<>(List.of(10L, 25L)), OptionalLong.of(130L))),
          false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms"})
    void shouldRejectATimeRangeWhenNoCommonCheckpointExistsAcrossPartitions(
        final String databaseType) {
      // given - partition 2 only has a checkpoint that partition 1 does not have
      stubMetadata(1, singleCheckpointMetadata(1, 1L));
      stubMetadata(2, singleCheckpointMetadata(2, 2L));
      stubBackupPartitionCount(1L, 2);
      final var validator = validatorFor(databaseType, 2, 2, backupStore);

      // when
      final var result =
          validator.validate(
              timeRangeRequest(
                  databaseType, CHECKPOINT_TIMESTAMP, CHECKPOINT_TIMESTAMP.plusSeconds(3600)));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Could not find common checkpoint across partitions");
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "rdbms"})
    void shouldRejectATimeRangeWhenBackupMetadataIsMissingForAPartition(final String databaseType) {
      // given - partitions 1 and 3 have no metadata. With exported positions the error reports
      // every missing partition; without them the count is read from partition 1 alone first
      when(backupStore.loadBackupMetadata(1))
          .thenReturn(CompletableFuture.completedFuture(Optional.empty()));
      stubMetadata(2, singleCheckpointMetadata(2));
      when(backupStore.loadBackupMetadata(3))
          .thenReturn(CompletableFuture.completedFuture(Optional.empty()));
      stubBackupPartitionCount(1L, 3);
      final var validator = validatorFor(databaseType, 3, 3, backupStore);

      // when
      final var result =
          validator.validate(
              timeRangeRequest(
                  databaseType, CHECKPOINT_TIMESTAMP, CHECKPOINT_TIMESTAMP.plusSeconds(3600)));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "none".equals(databaseType)
                  ? "No backup metadata found for partition(s): [1]"
                  : "No backup metadata found for partition(s): [1, 3]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldRejectATimeRangeWithoutQueryingTheBackupStore(final String databaseType) {
      // given
      final var validator = validatorFor(databaseType, 2, 2, backupStore);

      // when
      final var result =
          validator.validate(
              timeRangeRequest(
                  databaseType, CHECKPOINT_TIMESTAMP, CHECKPOINT_TIMESTAMP.plusSeconds(3600)));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage(
              "Time range restore (from/to) is not supported for %s.".formatted(databaseType));
      verifyNoInteractions(backupStore);
    }

    @ParameterizedTest
    @ValueSource(strings = {"elasticsearch", "opensearch"})
    void shouldRejectNoBackupIdWithoutQueryingTheBackupStore(final String databaseType) {
      // given
      final var validator = validatorFor(databaseType, 2, 2, backupStore);

      // when
      final var result = validator.validate(rdbmsRequest(databaseType));

      // then
      assertThat(assertInvalid(result))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("No backupId specified");
      verifyNoInteractions(backupStore);
    }
  }
}
