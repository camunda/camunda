/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore.validation;

import static io.camunda.zeebe.backup.management.BackupMetadataSyncer.MAPPER;
import static java.util.Objects.requireNonNull;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreRequest;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationManagementRequest.RestoreResolvedRequest;
import io.camunda.zeebe.dynamic.config.api.ClusterConfigurationRequestValidator;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.restore.RestoreFailure.BackupNotFound;
import io.camunda.zeebe.restore.RestoreFailure.BackupStoreFailure;
import io.camunda.zeebe.restore.RestoreFailure.InvalidArgument;
import io.camunda.zeebe.restore.RestoreFailure.InvalidState;
import io.camunda.zeebe.restore.RestoreFailure.Reason;
import io.camunda.zeebe.restore.RestorePointResolver;
import io.camunda.zeebe.restore.RestorePointResolver.RestorableBackups;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.concurrency.FuturesUtil;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Validates {@link RestoreRequest}s submitted through the cluster-configuration API while a broker
 * is in recovery mode.
 */
@NullMarked
public final class RestoreValidator
    implements ClusterConfigurationRequestValidator<RestoreRequest, RestoreResolvedRequest> {
  private static final Logger LOG = LoggerFactory.getLogger(RestoreValidator.class);
  // The request sender's timeout is 10sec, fail validation fast if backup store is
  // unavailable to release resources.
  private static final Duration BACKUP_RESOLUTION_TIMEOUT = Duration.ofSeconds(10);
  private final @Nullable BackupStore backupStore;
  private final @Nullable IntFunction<@Nullable Long> exportedPositionSupplier;
  private final int partitionCount;

  public RestoreValidator(
      final int partitionCount,
      final @Nullable BackupStore backupStore,
      final @Nullable IntFunction<@Nullable Long> exportedPositionSupplier) {
    this.backupStore = backupStore;
    this.exportedPositionSupplier = exportedPositionSupplier;
    this.partitionCount = partitionCount;
  }

  @Override
  public Class<RestoreRequest> requestType() {
    return RestoreRequest.class;
  }

  @Override
  public Either<Exception, RestoreResolvedRequest> validate(final RestoreRequest request) {
    if (backupStore == null) {
      return Either.left(
          new InvalidState(
              Reason.INVALID_REQUEST,
              "Cannot restore: no backup store is configured on this broker."));
    }
    final RestoreResolvedRequest resolvedRequest;
    try {
      validateParameters(request);
      resolvedRequest = new RestoreResolvedRequest(resolvePartitions(request), request.dryRun());
    } catch (final Exception e) {
      return Either.left(e);
    }

    return Either.right(resolvedRequest);
  }

  @VisibleForTesting
  void validateParameters(final RestoreRequest request) {
    final var parameters = request.arguments().parameters();
    final var instantFrom = parseTimestamp(parameters.from(), "from");
    final var instantTo = parseTimestamp(parameters.to(), "to");
    final var hasTimeRange = hasTimeRange(instantFrom, instantTo);
    final var hasBackupIds = !parameters.backupIds().isEmpty();
    rejectIf(
        hasBackupIds && hasTimeRange,
        "Cannot specify both backupId and from/to parameters. Choose one approach.");

    final var databaseType = request.arguments().databaseType().toLowerCase();
    switch (databaseType) {
      case "rdbms", "none" -> {
        rejectIf(
            hasTimeRange && !request.arguments().continuousBackups(),
            "Time range restore (from/to) is only supported for continuous backups.");

        rejectIf(
            instantFrom != null && instantTo != null && instantFrom.isAfter(instantTo),
            "Invalid time range: from (%s) must be before to (%s)"
                .formatted(instantFrom, instantTo));
        rejectIf(
            !hasBackupIds && !hasTimeRange && exportedPositionSupplier == null,
            "Cannot resolve a restore point: no backupId was specified and no exported-position "
                + "data is available. Specify a backupId, or a time range with from.");
        // Without exported positions, only `from` tells which range of backups to restore from.
        rejectIf(
            hasTimeRange && instantFrom == null && exportedPositionSupplier == null,
            "Cannot resolve a restore point: from is required for a time range restore when no "
                + "exported-position data is available.");
      }
      case "elasticsearch", "opensearch" -> {
        rejectIf(
            hasTimeRange,
            "Time range restore (from/to) is not supported for %s.".formatted(databaseType));
        rejectIf(!hasBackupIds, "No backupId specified");
        rejectIf(
            parameters.backupIds().size() > 1,
            "Cannot restore from multiple backups against database type %s"
                .formatted(databaseType));
      }
      default ->
          throw new InvalidState(
              Reason.INVALID_REQUEST,
              "Invalid database type: " + request.arguments().databaseType());
    }
  }

  private Map<Integer, PartitionRestore> resolvePartitions(final RestoreRequest request) {
    final var backupIds = request.arguments().parameters().backupIds();
    if (!backupIds.isEmpty()) {
      return resolveBackupsByPartition(backupIds);
    }
    return resolveRestorePoint(request);
  }

  private Map<Integer, PartitionRestore> resolveBackupsByPartition(final List<Long> backupIds) {
    final var restore = PartitionRestore.ofBackups(backupIds);
    final var lastBackupId = restore.backupIds().last();
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    final var restoredPartitionCount = backupPartitionCount(store, lastBackupId);
    if (exportedPositionSupplier != null) {
      // A database that already holds exported positions has to belong to the partitions of the
      // backup. One without any is restored from scratch, so the backup alone decides.
      final var exportedPartitionCount = availableExportedPositions(exportedPositionSupplier);
      if (!exportedPartitionCount.isEmpty()) {
        verifyPartitionCountsAgree(
            lastBackupId, restoredPartitionCount, exportedPartitionCount.size());
      }
    }
    final var partitions = IntStream.rangeClosed(1, restoredPartitionCount).boxed().toList();
    awaitResult(
        FuturesUtil.parTraverse(
            partitions, partition -> verifyBackupsExist(store, partition, restore)));
    return partitions.stream()
        .collect(Collectors.toMap(partition -> partition, partition -> restore));
  }

  private CompletableFuture<@Nullable Void> verifyBackupsExist(
      final BackupStore store, final int partitionId, final PartitionRestore restore) {
    return FuturesUtil.traverseIgnoring(
        restore.backupIds(),
        backupId -> verifyBackupExists(store, partitionId, backupId),
        Runnable::run);
  }

  private CompletableFuture<Void> verifyBackupExists(
      final BackupStore store, final int partitionId, final long backupId) {
    final var searchPattern =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.of(partitionId), CheckpointPattern.of(backupId));
    return store
        .list(searchPattern)
        .thenAccept(
            statuses -> {
              if (statuses.stream()
                  .noneMatch(status -> status.statusCode() == BackupStatusCode.COMPLETED)) {
                throw new BackupNotFound(
                    "No completed backup found for partition %d with backup id %d"
                        .formatted(partitionId, backupId));
              }
            });
  }

  /**
   * Restores every partition to the resolved checkpoint, at that partition's own position of it.
   */
  private Map<Integer, PartitionRestore> resolveRestorePoint(final RestoreRequest request) {
    return findBackups(request).partitions();
  }

  private RestorableBackups findBackups(final RestoreRequest request) {
    final Instant instantTo = parseTimestamp(request.arguments().parameters().to(), "to");
    final Instant instantFrom = parseTimestamp(request.arguments().parameters().from(), "from");
    if (exportedPositionSupplier == null) {
      // No secondary storage to keep consistent with: restore the partitions of the backup the
      // time range resolves to.
      if (instantFrom == null) {
        throw new InvalidArgument(
            "from is required to restore a time range without exported positions");
      }
      final var restoredPartitionCount = timeRangePartitionCount(instantFrom, instantTo);
      final var restorableBackups =
          RestorePointResolver.resolve(
              loadMetadataForAllPartitions(restoredPartitionCount), instantFrom, instantTo, null);
      verifyBackupsHoldThePartitions(restorableBackups, restoredPartitionCount);
      return restorableBackups;
    }
    final var exportedPositions =
        requireExportedPositions(exportedPositions(exportedPositionSupplier, partitionCount));
    LOG.info("Exported positions for all partitions: {}", exportedPositions);
    final var metadataByPartition = loadMetadataForAllPartitions(exportedPositions.size());
    final var restorableBackups =
        RestorePointResolver.resolve(
            metadataByPartition, instantFrom, instantTo, exportedPositions);
    verifyBackupsHoldThePartitions(restorableBackups, exportedPositions.size());
    return restorableBackups;
  }

  /**
   * The partition count of the first backup partition 1 resolves to; every backup holds partition
   * 1. A scale up between that backup and the checkpoint to restore to is rejected by {@link
   * #verifyBackupsHoldThePartitions}.
   */
  private int timeRangePartitionCount(final Instant from, final @Nullable Instant to) {
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    final var firstPartition =
        RestorePointResolver.resolve(loadMetadataForAllPartitions(1), from, to, null)
            .partitions()
            .get(1);
    final var firstBackup =
        requireNonNull(firstPartition, "Partition 1 must be resolved").backupIds().first();
    return backupPartitionCount(store, firstBackup);
  }

  /**
   * Verifies that the partitions at the checkpoint to restore to are the expected ones: those the
   * RDBMS holds exported positions for, or without a secondary storage those of the first backup
   * partition 1 restores from.
   *
   * <p>A backup's descriptor records the partitions at that backup, not at the checkpoint. Every
   * partition's log is cut at the checkpoint, so the last backup at or before it decides, not the
   * backup the log is taken from: for a marker, that one comes after the checkpoint and can have
   * been taken after a scale up.
   */
  @VisibleForTesting
  void verifyBackupsHoldThePartitions(
      final RestorableBackups restorableBackups, final int expectedPartitionCount) {
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    final var checkpointId = restorableBackups.globalCheckpointId();
    final var backups = restorableBackups.partitions().values();
    backups.stream()
        .map(partition -> lastBackupUpTo(partition, checkpointId))
        .distinct()
        .sorted()
        .forEach(
            backup ->
                verifyPartitionCountsAgree(
                    backup, backupPartitionCount(store, backup), expectedPartitionCount));
    backups.stream()
        .map(partition -> partition.backupIds().last())
        .filter(lastBackup -> lastBackup > checkpointId)
        .distinct()
        .sorted()
        .forEach(
            lastBackup ->
                verifyCheckpointPrecedesScaleUp(
                    checkpointId,
                    lastBackup,
                    descriptorPartitionCount(store, lastBackup),
                    expectedPartitionCount));
  }

  private static long lastBackupUpTo(final PartitionRestore partition, final long checkpointId) {
    final var backupsUpTo = partition.backupIds().headSet(checkpointId + 1);
    if (backupsUpTo.isEmpty()) {
      throw new InvalidState(
          Reason.BACKUPS_INCONSISTENT,
          "Cannot restore: none of the backups %s is at or before checkpoint %d"
              .formatted(partition.backupIds(), checkpointId));
    }
    return backupsUpTo.last();
  }

  /**
   * The partitions changed between the last backup before the checkpoint and the one after it, and
   * no descriptor tells on which side of the checkpoint. An added partition takes part in the
   * checkpoints taken once it is bootstrapped, so the first of them holding the checkpoint shows
   * that the scale up had started by then, and the restore is rejected.
   *
   * <p>A checkpoint taken after the scale up started, but before its partitions were bootstrapped,
   * is not detected.
   */
  private void verifyCheckpointPrecedesScaleUp(
      final long checkpointId,
      final long backupAfterCheckpoint,
      final int backupPartitionCount,
      final int expectedPartitionCount) {
    if (backupPartitionCount == expectedPartitionCount) {
      return;
    }
    if (backupPartitionCount < expectedPartitionCount
        || holdsCheckpoint(expectedPartitionCount + 1, checkpointId)) {
      throw new InvalidState(
          Reason.BACKUPS_INCONSISTENT,
          "Cannot restore: checkpoint %d was taken while the partitions changed to the %d of backup %d, but %d partitions are expected"
              .formatted(
                  checkpointId,
                  backupPartitionCount,
                  backupAfterCheckpoint,
                  expectedPartitionCount));
    }
  }

  private boolean holdsCheckpoint(final int partitionId, final long checkpointId) {
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    return awaitResult(store.loadBackupMetadata(partitionId))
        .flatMap(bytes -> parseMetadata(partitionId, bytes))
        .map(BackupMetadata::checkpoints)
        .orElse(List.of())
        .stream()
        .anyMatch(checkpoint -> checkpoint.checkpointId() == checkpointId);
  }

  private static void verifyPartitionCountsAgree(
      final long backupId, final int backupPartitionCount, final int expectedPartitionCount) {
    if (backupPartitionCount != expectedPartitionCount) {
      throw new InvalidState(
          Reason.BACKUPS_INCONSISTENT,
          "Cannot restore: backup %d was taken with %d partitions, but %d partitions are expected"
              .formatted(backupId, backupPartitionCount, expectedPartitionCount));
    }
  }

  /**
   * The partition count recorded in the descriptor of the given backup, rejected if the group holds
   * fewer partitions.
   *
   * <p>Restoring a backup taken before a scale up leaves the group with that backup's partitions,
   * so restoring forward again to a backup with more partitions than that is rejected here: the
   * group has no partitions to restore them into.
   */
  private int backupPartitionCount(final BackupStore store, final long backupId) {
    final var backupPartitionCount = descriptorPartitionCount(store, backupId);
    if (backupPartitionCount > partitionCount) {
      throw new InvalidArgument(
          "Cannot restore backup %d: it has %d partitions, but the partition group only has %d"
              .formatted(backupId, backupPartitionCount, partitionCount));
    }
    return backupPartitionCount;
  }

  /**
   * The partition count recorded in the descriptor of the given backup, on any partition since
   * every partition's backup records the same count.
   */
  private int descriptorPartitionCount(final BackupStore store, final long backupId) {
    return awaitResult(store.list(lookupWildcard(backupId))).stream()
        .filter(status -> status.statusCode() == BackupStatusCode.COMPLETED)
        .findAny()
        .flatMap(BackupStatus::descriptor)
        .orElseThrow(
            () ->
                new BackupNotFound(
                    "No completed backup found with backup id %d".formatted(backupId)))
        .numberOfPartitions();
  }

  /**
   * The exported positions of the partitions the RDBMS holds, which are the partitions of the
   * backup to restore: partitions 1 up to the first one without an exported position. Partitions
   * without one after that are fine, e.g. those a scale-up added after the database was restored to
   * the backups, but a position after a missing one means the database is inconsistent.
   */
  private Map<Integer, Long> exportedPositions(
      final IntFunction<@Nullable Long> positionSupplier, final int partitionCount) {
    final var positions = new HashMap<Integer, Long>();
    var firstMissing = 0;
    for (int partition = 1; partition <= partitionCount; partition++) {
      final var position = positionSupplier.apply(partition);
      if (position == null) {
        if (firstMissing == 0) {
          firstMissing = partition;
        }
      } else if (firstMissing != 0) {
        throw new InvalidState(
            Reason.INVALID_REQUEST,
            "The RDBMS holds an exported position for partition %d but none for partition %d"
                .formatted(partition, firstMissing));
      } else {
        positions.put(partition, position);
      }
    }
    return Map.copyOf(positions);
  }

  /**
   * The exported positions of the RDBMS, or none if they cannot be read. A database that is about
   * to be restored into may not have its schema yet, which only the restore creates, so a failure
   * to read is not an inconsistency; a gap between the positions still is.
   */
  private Map<Integer, Long> availableExportedPositions(
      final IntFunction<@Nullable Long> positionSupplier) {
    try {
      return exportedPositions(positionSupplier, partitionCount);
    } catch (final IllegalStateException inconsistentPositions) {
      throw inconsistentPositions;
    } catch (final RuntimeException e) {
      LOG.warn("Exported positions are not available, restoring from the backup alone", e);
      return Map.of();
    }
  }

  private static Map<Integer, Long> requireExportedPositions(final Map<Integer, Long> positions) {
    if (positions.isEmpty()) {
      throw new InvalidState(
          Reason.INVALID_REQUEST, "No exported position found for partition 1 in RDBMS");
    }
    return positions;
  }

  private List<BackupMetadata> loadMetadataForAllPartitions(final int partitionCount) {
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    final var metadataByPartition =
        awaitResult(
            FuturesUtil.parTraverse(
                IntStream.rangeClosed(1, partitionCount).boxed().toList(),
                partition ->
                    store
                        .loadBackupMetadata(partition)
                        .thenApply(
                            optBytes -> optBytes.flatMap(bytes -> parseMetadata(partition, bytes)))
                        .thenApply(metadata -> Map.entry(partition, metadata))));

    final var missingPartitions =
        metadataByPartition.stream()
            .filter(entry -> entry.getValue().isEmpty())
            .map(Entry::getKey)
            .toList();
    if (!missingPartitions.isEmpty()) {
      throw new InvalidState(
          Reason.BACKUPS_INCONSISTENT,
          "No backup metadata found for partition(s): " + missingPartitions);
    }
    return metadataByPartition.stream().map(entry -> entry.getValue().orElseThrow()).toList();
  }

  private static Optional<BackupMetadata> parseMetadata(final int partitionId, final byte[] bytes) {
    try {
      return Optional.of(MAPPER.readValue(bytes, BackupMetadata.class));
    } catch (final IOException e) {
      LOG.warn("Failed to parse backup metadata for partition {}", partitionId, e);
      return Optional.empty();
    }
  }

  private BackupIdentifierWildcardImpl lookupWildcard(final long backupId) {
    return new BackupIdentifierWildcardImpl(
        Optional.empty(), Optional.empty(), CheckpointPattern.of(backupId));
  }

  private static <T> T awaitResult(final CompletableFuture<T> future) {
    try {
      return future.get(BACKUP_RESOLUTION_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    } catch (final ExecutionException e) {
      throw resolutionFailure(e.getCause());
    } catch (final TimeoutException e) {
      throw new InvalidState(
          Reason.BACKUP_STORE_UNAVAILABLE,
          "Timed out after %s waiting to resolve backups".formatted(BACKUP_RESOLUTION_TIMEOUT),
          e);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while resolving backups", e);
    }
  }

  /** Rejects the request as invalid if the condition holds. */
  private static void rejectIf(final boolean condition, final String message) {
    if (condition) {
      throw new InvalidArgument(message);
    }
  }

  /**
   * What resolving backups failed with. The cluster restore API maps the types this validator
   * raises to its responses, so these, and the same types from the store, are passed on as they
   * are; anything else the store failed with is wrapped to name its reason, which the API still
   * maps as before.
   */
  private static RuntimeException resolutionFailure(final @Nullable Throwable cause) {
    if (cause instanceof IllegalArgumentException
        || cause instanceof IllegalStateException
        || cause instanceof NoSuchElementException) {
      return (RuntimeException) cause;
    }
    final var reason = storeFailureReason(cause);
    if (cause instanceof RuntimeException) {
      return new BackupStoreFailure(reason, cause);
    }
    if (cause instanceof Exception) {
      return new InvalidState(reason, "Failed to resolve backups", cause);
    }
    return new IllegalStateException("Failed to resolve backups", cause);
  }

  /**
   * Why the store failed. Each store wraps what went wrong in an exception of its own, so only the
   * parser's exception in the cause chain tells content it could not parse, such as a corrupt
   * backup manifest, apart from the store being unreachable, where retrying may help.
   */
  private static Reason storeFailureReason(final @Nullable Throwable failure) {
    if (hasCause(failure, JsonProcessingException.class)) {
      return Reason.BACKUPS_INCONSISTENT;
    }
    return Reason.BACKUP_STORE_UNAVAILABLE;
  }

  private static boolean hasCause(final @Nullable Throwable failure, final Class<?> type) {
    final Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Throwable current = failure;
        current != null && seen.add(current);
        current = current.getCause()) {
      if (type.isInstance(current)) {
        return true;
      }
    }
    return false;
  }

  private static boolean hasTimeRange(@Nullable final Instant from, @Nullable final Instant to) {
    return from != null || to != null;
  }

  private static @Nullable Instant parseTimestamp(
      final @Nullable String value, final String field) {
    if (value == null) {
      return null;
    }
    try {
      return OffsetDateTime.parse(value).toInstant();
    } catch (final DateTimeParseException e) {
      throw new InvalidArgument(
          "Invalid %s timestamp '%s': must be an ISO 8601 date-time.".formatted(field, value));
    }
  }
}
