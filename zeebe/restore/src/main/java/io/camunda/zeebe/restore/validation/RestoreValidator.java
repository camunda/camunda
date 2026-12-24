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
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.log.BackupLogException;
import io.camunda.zeebe.backup.log.BackupLogView;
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
import io.camunda.zeebe.restore.RestorePointResolver.UploadedLogTail;
import io.camunda.zeebe.restore.TailLogSource;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId.SnapshotParseResult.Parsed;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.concurrency.FuturesUtil;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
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
  // Bounds the object store requests reading uploaded logs, as one store serves all partitions.
  private static final int TAIL_PROBE_CONCURRENCY = 8;
  private final @Nullable BackupStore backupStore;
  private final @Nullable IntFunction<@Nullable Long> exportedPositionSupplier;
  private final int partitionCount;
  private final InstantSource clock;
  // Bounds the backup store lookups that reading the uploaded logs awaits, across all requests. A
  // lookup holds its permit until the store completes it, even after the probe awaiting it was
  // interrupted at the deadline: cancelling the future would not stop the I/O GCS or Azure already
  // run on a thread of their own, so the permit has to outlive the probe.
  private final Semaphore tailLookupPermits = new Semaphore(TAIL_PROBE_CONCURRENCY);

  public RestoreValidator(
      final int partitionCount,
      final @Nullable BackupStore backupStore,
      final @Nullable IntFunction<@Nullable Long> exportedPositionSupplier) {
    this(partitionCount, backupStore, exportedPositionSupplier, InstantSource.system());
  }

  /**
   * @param clock measures the time resolving one request reads from the backup store
   */
  @VisibleForTesting
  RestoreValidator(
      final int partitionCount,
      final @Nullable BackupStore backupStore,
      final @Nullable IntFunction<@Nullable Long> exportedPositionSupplier,
      final InstantSource clock) {
    this.backupStore = backupStore;
    this.exportedPositionSupplier = exportedPositionSupplier;
    this.partitionCount = partitionCount;
    this.clock = clock;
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
      // one deadline for every store read, so validation fails before the request sender gives up
      final var deadline = newDeadline();
      resolvedRequest =
          new RestoreResolvedRequest(resolvePartitions(request, deadline), request.dryRun());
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

  private Instant newDeadline() {
    return clock.instant().plus(BACKUP_RESOLUTION_TIMEOUT);
  }

  private Map<Integer, PartitionRestore> resolvePartitions(
      final RestoreRequest request, final Instant deadline) {
    final var backupIds = request.arguments().parameters().backupIds();
    if (!backupIds.isEmpty()) {
      return resolveBackupsByPartition(backupIds, deadline);
    }
    return resolveRestorePoint(request, deadline);
  }

  private Map<Integer, PartitionRestore> resolveBackupsByPartition(
      final List<Long> backupIds, final Instant deadline) {
    final var restore = PartitionRestore.ofBackups(backupIds);
    final var lastBackupId = restore.backupIds().last();
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    final var restoredPartitionCount = backupPartitionCount(store, lastBackupId, deadline);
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
            partitions, partition -> verifyBackupsExist(store, partition, restore)),
        deadline);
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
  private Map<Integer, PartitionRestore> resolveRestorePoint(
      final RestoreRequest request, final Instant deadline) {
    return findBackups(request, deadline).partitions();
  }

  private RestorableBackups findBackups(final RestoreRequest request, final Instant deadline) {
    final Instant instantTo = parseTimestamp(request.arguments().parameters().to(), "to");
    final Instant instantFrom = parseTimestamp(request.arguments().parameters().from(), "from");
    if (exportedPositionSupplier == null) {
      // No secondary storage to keep consistent with: restore the partitions of the backup the
      // time range resolves to.
      if (instantFrom == null) {
        throw new InvalidArgument(
            "from is required to restore a time range without exported positions");
      }
      // Partition 1 resolves the partition count; its metadata and log tail are reused for all.
      final var firstPartition = loadMetadataForPartitions(1, 1, deadline);
      final var fromBackupsAlone =
          findFromBackupsAlone(firstPartition, instantFrom, instantTo, deadline);
      if (fromBackupsAlone.isPresent()) {
        return fromBackupsAlone.get();
      }
      final var firstPartitionTails = uploadedLogTails(firstPartition, instantFrom, null, deadline);
      final var restoredPartitionCount =
          timeRangePartitionCount(
              firstPartition, firstPartitionTails, instantFrom, instantTo, deadline);
      final var otherPartitions = loadMetadataForPartitions(2, restoredPartitionCount, deadline);
      final var uploadedLogTails = new HashMap<>(firstPartitionTails);
      uploadedLogTails.putAll(uploadedLogTails(otherPartitions, instantFrom, null, deadline));
      final var metadataByPartition =
          Stream.concat(firstPartition.stream(), otherPartitions.stream()).toList();
      final var restorableBackups =
          RestorePointResolver.resolve(
              metadataByPartition, instantFrom, instantTo, null, uploadedLogTails);
      verifyRequiredBackups(
          restorableBackups, metadataByPartition, restoredPartitionCount, deadline);
      return restorableBackups;
    }
    final var exportedPositions =
        requireExportedPositions(exportedPositions(exportedPositionSupplier, partitionCount));
    LOG.info("Exported positions for all partitions: {}", exportedPositions);
    final var metadataByPartition =
        loadMetadataForPartitions(1, exportedPositions.size(), deadline);
    final var restorableBackups =
        resolveFromBackupsAlone(metadataByPartition, instantFrom, instantTo, exportedPositions)
            .orElseGet(
                () ->
                    RestorePointResolver.resolve(
                        metadataByPartition,
                        instantFrom,
                        instantTo,
                        exportedPositions,
                        uploadedLogTails(
                            metadataByPartition, instantFrom, exportedPositions, deadline)));
    verifyRequiredBackups(
        restorableBackups, metadataByPartition, exportedPositions.size(), deadline);
    return restorableBackups;
  }

  /**
   * Like {@link #resolveFromBackupsAlone}, but without exported positions, so the partitions to
   * restore are those {@link #restoredPartitionCount} reads from partition 1.
   */
  private Optional<RestorableBackups> findFromBackupsAlone(
      final List<BackupMetadata> firstPartition,
      final Instant from,
      final @Nullable Instant to,
      final Instant deadline) {
    final var firstPartitionRestore = resolveFromBackupsAlone(firstPartition, from, to, null);
    if (firstPartitionRestore.isEmpty()) {
      return Optional.empty();
    }
    final var restoredPartitionCount =
        restoredPartitionCount(firstPartition, firstPartitionRestore.get(), deadline);
    final var metadataByPartition =
        Stream.concat(
                firstPartition.stream(),
                loadMetadataForPartitions(2, restoredPartitionCount, deadline).stream())
            .toList();
    final var restorableBackups = resolveFromBackupsAlone(metadataByPartition, from, to, null);
    restorableBackups.ifPresent(
        backups ->
            verifyRequiredBackups(backups, metadataByPartition, restoredPartitionCount, deadline));
    return restorableBackups;
  }

  /**
   * The backups restoring every partition to the checkpoint closest to {@code to}, resolved from
   * the backups alone, or empty if they resolve to none or the logs uploaded past the partitions'
   * last backups may let another checkpoint be chosen instead. Such a log can only make a
   * checkpoint every partition recorded restorable on a partition whose backups alone cannot
   * restore it, such as a marker after that partition's last backup, even if the marker lies
   * between two backups on partition 1. The resolver tries partition 1's checkpoints by their
   * distance to {@code to}, ties going to the earlier one, so another checkpoint is only chosen if
   * it outranks the resolved one that way. If no checkpoint at or after {@code from} that every
   * partition recorded does and a log may make restorable, the logs cannot change the result, so
   * they are not read, and cannot fail a request they would not change. Without {@code to}, the
   * latest checkpoint is chosen, which a marker after the last backups would be.
   */
  private static Optional<RestorableBackups> resolveFromBackupsAlone(
      final List<BackupMetadata> metadataByPartition,
      final @Nullable Instant from,
      final @Nullable Instant to,
      final @Nullable Map<Integer, Long> exportedPositions) {
    if (to == null) {
      return Optional.empty();
    }
    final RestorableBackups restorableBackups;
    try {
      restorableBackups =
          RestorePointResolver.resolve(metadataByPartition, from, to, exportedPositions);
    } catch (final InvalidState e) {
      LOG.debug("The backups alone restore no checkpoint, reading the logs uploaded past them", e);
      return Optional.empty();
    }
    final var firstPartition = metadataByPartition.getFirst();
    final var resolved =
        firstPartition.checkpoints().stream()
            .filter(
                checkpoint -> checkpoint.checkpointId() == restorableBackups.globalCheckpointId())
            .findAny();
    if (resolved.isEmpty()) {
      return Optional.empty();
    }
    final var outranking =
        firstPartition.checkpoints().stream()
            .filter(checkpoint -> from == null || !checkpoint.checkpointTimestamp().isBefore(from))
            .filter(checkpoint -> outranks(checkpoint, resolved.get(), to))
            .filter(checkpoint -> recordedOnEveryPartition(metadataByPartition, checkpoint))
            .filter(checkpoint -> mayBeRestoredFromUploadedLog(metadataByPartition, checkpoint))
            .findFirst();
    if (outranking.isPresent()) {
      LOG.debug(
          "Checkpoint {} may be closer to {} than checkpoint {}, reading the logs uploaded past the last backups",
          outranking.get().checkpointId(),
          to,
          resolved.get().checkpointId());
      return Optional.empty();
    }
    return Optional.of(restorableBackups);
  }

  /**
   * Whether the log uploaded past the last backup of a partition's latest range can make {@code
   * checkpoint} restorable: it is a marker after that backup, as the resolver only continues a
   * range to markers after its last backup. A checkpoint at or before the last backup of every
   * partition's latest range, such as a marker between two ranges, is restorable from the backups
   * alone or not at all.
   */
  private static boolean mayBeRestoredFromUploadedLog(
      final List<BackupMetadata> metadataByPartition, final CheckpointEntry checkpoint) {
    return !checkpoint.checkpointType().shouldCreateBackup()
        && metadataByPartition.stream()
            .filter(metadata -> !metadata.ranges().isEmpty())
            .anyMatch(metadata -> checkpoint.checkpointId() > metadata.ranges().getLast().end());
  }

  /**
   * Whether the resolver tries {@code checkpoint} before {@code resolved} for {@code to}: it is
   * closer to {@code to}, or as close and earlier.
   */
  private static boolean outranks(
      final CheckpointEntry checkpoint, final CheckpointEntry resolved, final Instant to) {
    final int byDistance = distance(to, checkpoint).compareTo(distance(to, resolved));
    return byDistance < 0 || byDistance == 0 && checkpoint.checkpointId() < resolved.checkpointId();
  }

  private static Duration distance(final Instant to, final CheckpointEntry checkpoint) {
    return Duration.between(to, checkpoint.checkpointTimestamp()).abs();
  }

  private static boolean recordedOnEveryPartition(
      final List<BackupMetadata> metadataByPartition, final CheckpointEntry checkpoint) {
    return metadataByPartition.stream()
        .allMatch(
            metadata ->
                metadata.checkpoints().stream()
                    .anyMatch(recorded -> recorded.checkpointId() == checkpoint.checkpointId()));
  }

  private int timeRangePartitionCount(
      final List<BackupMetadata> firstPartitionMetadata,
      final Map<Integer, UploadedLogTail> firstPartitionTails,
      final Instant from,
      final @Nullable Instant to,
      final Instant deadline) {
    final var firstPartitionRestore =
        RestorePointResolver.resolve(firstPartitionMetadata, from, to, null, firstPartitionTails);
    return restoredPartitionCount(firstPartitionMetadata, firstPartitionRestore, deadline);
  }

  /**
   * The number of partitions to restore a time range into without secondary storage, read from
   * partition 1, which every checkpoint holds: the partition count the marker partition 1 resolves
   * to was taken with. When that checkpoint is a backup, or a marker without a recorded count, it
   * falls back to the partition count of the first backup partition 1 restores from. If another
   * partition disagrees, {@link #verifyRequiredBackups} rejects the restore.
   */
  private int restoredPartitionCount(
      final List<BackupMetadata> firstPartitionMetadata,
      final RestorableBackups firstPartitionRestore,
      final Instant deadline) {
    final long checkpointId = firstPartitionRestore.globalCheckpointId();
    final var recorded = recordedPartitionCount(firstPartitionMetadata, 1, checkpointId);
    if (recorded.isPresent()) {
      return requireGroupHolds("checkpoint " + checkpointId, recorded.getAsInt());
    }
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    final var firstBackup =
        requireNonNull(firstPartitionRestore.partitions().get(1), "Partition 1 must be resolved")
            .backupIds()
            .first();
    return backupPartitionCount(store, firstBackup, deadline);
  }

  /** Verifies the backups of a restore whose checkpoint records no partition count. */
  @VisibleForTesting
  void verifyRequiredBackups(
      final RestorableBackups restorableBackups, final int expectedPartitionCount) {
    verifyRequiredBackups(restorableBackups, List.of(), expectedPartitionCount, newDeadline());
  }

  /**
   * Verifies every backup a resolved restore reads: each partition's backups are completed on that
   * partition, and the completed descriptors of each backup agree on its partition count, which the
   * group must hold. A partition restores from an earlier backup's snapshot and continues with the
   * logs of the later ones, so a backup missing on one partition fails the restore as surely as a
   * missing last one, but only after it wiped the partitions. Each backup is listed once for all
   * partitions reading it, in ID order.
   *
   * <p>Every partition's log is cut at the checkpoint, so the partitions at the checkpoint have to
   * be the expected ones. A marker records them: the backup holding the log up to it is taken after
   * the marker, possibly after a scale up, so its descriptor does not tell. When the checkpoint is
   * that backup, or a marker that recorded no count, being created while scaling or before the
   * count was recorded, the partition's last backup has to record the expected partition count, as
   * the restored partitions are then those of the last backups. An earlier backup of a partition's
   * chain may have been taken before a scale up, with fewer partitions.
   *
   * @param metadataByPartition the backup metadata of the restored partitions, which hold the
   *     partition count each recorded for the checkpoint
   */
  private void verifyRequiredBackups(
      final RestorableBackups restorableBackups,
      final List<BackupMetadata> metadataByPartition,
      final int expectedPartitionCount,
      final Instant deadline) {
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    final var partitionsByBackup = new TreeMap<Long, SortedSet<Integer>>();
    final long checkpointId = restorableBackups.globalCheckpointId();
    final var lastBackups = new HashSet<Long>();
    new TreeMap<>(restorableBackups.partitions())
        .forEach(
            (partitionId, restore) -> {
              final var recorded =
                  recordedPartitionCount(metadataByPartition, partitionId, checkpointId);
              if (recorded.isEmpty()) {
                lastBackups.add(restore.backupIds().last());
              } else if (recorded.getAsInt() != expectedPartitionCount) {
                throw new InvalidState(
                    Reason.BACKUPS_INCONSISTENT,
                    "Cannot restore: checkpoint %d was taken with %d partitions, but %d partitions are expected"
                        .formatted(checkpointId, recorded.getAsInt(), expectedPartitionCount));
              }
            });
    restorableBackups
        .partitions()
        .forEach(
            (partitionId, restore) ->
                restore
                    .backupIds()
                    .forEach(
                        backupId ->
                            partitionsByBackup
                                .computeIfAbsent(backupId, id -> new TreeSet<>())
                                .add(partitionId)));
    partitionsByBackup.forEach(
        (backupId, partitions) -> {
          final var statuses = awaitResult(store.list(lookupWildcard(backupId)), deadline);
          final int backupPartitionCount = backupPartitionCount(backupId, statuses);
          if (lastBackups.contains(backupId)) {
            verifyPartitionCountsAgree(backupId, backupPartitionCount, expectedPartitionCount);
          }
          verifyNoMorePartitionsBeforeCheckpoint(
              backupId, statuses, restorableBackups, expectedPartitionCount);
          final var completedPartitions =
              statuses.stream()
                  .filter(status -> status.statusCode() == BackupStatusCode.COMPLETED)
                  .map(status -> status.id().partitionId())
                  .collect(Collectors.toSet());
          final var missingPartitions =
              partitions.stream()
                  .filter(partition -> !completedPartitions.contains(partition))
                  .toList();
          if (!missingPartitions.isEmpty()) {
            throw new BackupNotFound(
                "No completed backup found for partition(s) %s with backup id %d"
                    .formatted(missingPartitions, backupId));
          }
        });
  }

  /**
   * A backup a partition restores from that was taken before the restored checkpoint may have fewer
   * partitions than expected, as it was taken before a scale up, but never more: its snapshot has
   * no partition to be restored into. The standalone restore rejects such a chain only after it
   * wiped the partitions, so it is rejected here, before. A backup taken after the checkpoint only
   * provides the log up to it, which the partitions it was taken with do not change.
   */
  private static void verifyNoMorePartitionsBeforeCheckpoint(
      final long backupId,
      final Collection<BackupStatus> statuses,
      final RestorableBackups restorableBackups,
      final int expectedPartitionCount) {
    for (final var status : statuses) {
      final var restore = restorableBackups.partitions().get(status.id().partitionId());
      if (status.statusCode() != BackupStatusCode.COMPLETED
          || restore == null
          || restore.checkpointPosition().isEmpty()) {
        continue;
      }
      final var descriptor = status.descriptor().orElseThrow();
      if (descriptor.checkpointPosition() < restore.checkpointPosition().getAsLong()
          && descriptor.numberOfPartitions() > expectedPartitionCount) {
        throw new InvalidState(
            Reason.BACKUPS_INCONSISTENT,
            "Cannot restore: backup %d, taken before the restored checkpoint, was taken with %d partitions, but %d partitions are expected"
                .formatted(backupId, descriptor.numberOfPartitions(), expectedPartitionCount));
      }
    }
  }

  /** The partition count the given partition recorded for the checkpoint, if any. */
  private static OptionalInt recordedPartitionCount(
      final List<BackupMetadata> metadataByPartition,
      final int partitionId,
      final long checkpointId) {
    return metadataByPartition.stream()
        .filter(metadata -> metadata.partitionId() == partitionId)
        .flatMap(metadata -> metadata.checkpoints().stream())
        .filter(checkpoint -> checkpoint.checkpointId() == checkpointId)
        .findAny()
        .map(CheckpointEntry::numberOfPartitions)
        .orElse(OptionalInt.empty());
  }

  /**
   * The partitions to restore are those of the last backup, which have to be the expected ones:
   * those the RDBMS holds exported positions for, or without a secondary storage those {@link
   * #restoredPartitionCount} read from partition 1.
   */
  private static void verifyPartitionCountsAgree(
      final long backupId, final int backupPartitionCount, final int expectedPartitionCount) {
    if (backupPartitionCount != expectedPartitionCount) {
      throw new InvalidState(
          Reason.BACKUPS_INCONSISTENT,
          "Cannot restore: backup %d was taken with %d partitions, but %d partitions are expected"
              .formatted(backupId, backupPartitionCount, expectedPartitionCount));
    }
  }

  private int backupPartitionCount(
      final BackupStore store, final long backupId, final Instant deadline) {
    return backupPartitionCount(
        backupId, awaitResult(store.list(lookupWildcard(backupId)), deadline));
  }

  /**
   * The partition count recorded in the descriptors of the given backup, which every partition's
   * completed backup must agree on, rejected if the group holds fewer partitions. A completed
   * backup without a descriptor, or partitions disagreeing on the count, cannot tell which
   * partitions the backup holds, so the backups are inconsistent.
   *
   * <p>Restoring a backup taken before a scale up leaves the group with that backup's partitions,
   * so restoring forward again to a backup with more partitions than that is rejected here: the
   * group has no partitions to restore them into.
   *
   * @param statuses the statuses of the backup on every partition
   */
  private int backupPartitionCount(final long backupId, final Collection<BackupStatus> statuses) {
    BackupStatus counted = null;
    for (final var status : statuses) {
      if (status.statusCode() != BackupStatusCode.COMPLETED) {
        continue;
      }
      final int numberOfPartitions = numberOfPartitions(backupId, status);
      if (counted == null) {
        counted = status;
      } else if (numberOfPartitions != numberOfPartitions(backupId, counted)) {
        throw new InvalidState(
            Reason.BACKUPS_INCONSISTENT,
            "Cannot restore: backup %d was taken with %d partitions on partition %d, but with %d on partition %d"
                .formatted(
                    backupId,
                    numberOfPartitions(backupId, counted),
                    counted.id().partitionId(),
                    numberOfPartitions,
                    status.id().partitionId()));
      }
    }
    if (counted == null) {
      throw new BackupNotFound("No completed backup found with backup id %d".formatted(backupId));
    }
    return requireGroupHolds("backup " + backupId, numberOfPartitions(backupId, counted));
  }

  /**
   * The given partition count of what is restored, rejected if the group holds fewer partitions: no
   * broker holds the partitions above the group's to restore them into.
   */
  private int requireGroupHolds(final String restored, final int restoredPartitionCount) {
    if (restoredPartitionCount > partitionCount) {
      throw new InvalidArgument(
          "Cannot restore %s: it has %d partitions, but the partition group only has %d"
              .formatted(restored, restoredPartitionCount, partitionCount));
    }
    return restoredPartitionCount;
  }

  private static int numberOfPartitions(final long backupId, final BackupStatus completed) {
    return completed
        .descriptor()
        .orElseThrow(
            () ->
                new InvalidState(
                    Reason.BACKUPS_INCONSISTENT,
                    "Cannot restore: completed backup %d of partition %d has no descriptor"
                        .formatted(backupId, completed.id().partitionId())))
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

  /**
   * The uploaded log tail past the last backup of each given partition's latest range, by partition
   * id, for each partition whose log was uploaded beyond that backup's checkpoint. A marker taken
   * after the backup can be restored up to it. Without an object store, no log is uploaded.
   *
   * <p>Only partitions that {@link RestorePointResolver#mayContinueLatestRange may continue their
   * latest range} are read, as the resolver uses no other tail, so an unreadable tail of a range
   * the restore cannot start from does not fail a request an earlier range answers. Which of the
   * checkpoints the restore then chooses, the resolver alone decides from the tails. They are read
   * by a bounded number of virtual threads, as the object store blocks its caller, until {@code
   * deadline}; whatever is still reading then is interrupted.
   *
   * @param from the lower time bound of the restore, if any
   * @param exportedPositions the exported position of each partition, if the restore keeps
   *     secondary storage consistent
   */
  private Map<Integer, UploadedLogTail> uploadedLogTails(
      final List<BackupMetadata> partitions,
      final @Nullable Instant from,
      final @Nullable Map<Integer, Long> exportedPositions,
      final Instant deadline) {
    final var continuingPartitions =
        partitions.stream()
            .filter(
                metadata ->
                    RestorePointResolver.mayContinueLatestRange(
                        metadata,
                        from,
                        exportedPositions == null
                            ? null
                            : exportedPositions.get(metadata.partitionId()),
                        // a backup holding more partitions than the group is never restored
                        partitionCount))
            .toList();
    if (continuingPartitions.isEmpty()) {
      return Map.of();
    }
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    final ObjectStore objectStore;
    try {
      objectStore = store.objectStore();
    } catch (final UnsupportedOperationException e) {
      LOG.debug("The backup store exposes no object store, so no uploaded log can be restored", e);
      return Map.of();
    }
    // footers are read on the probe threads, so no read escapes their bound or their interrupt
    final var logView = new BackupLogView(objectStore, Runnable::run);
    final List<Callable<Optional<UploadedLogTail>>> probes =
        continuingPartitions.stream()
            .<Callable<Optional<UploadedLogTail>>>map(
                metadata -> () -> uploadedLogTail(store, logView, metadata))
            .toList();
    final var executor =
        Executors.newFixedThreadPool(
            TAIL_PROBE_CONCURRENCY, Thread.ofVirtual().name("restore-log-tail-", 0).factory());
    try {
      final var results =
          executor.invokeAll(probes, remainingMillis(deadline), TimeUnit.MILLISECONDS);
      final var tails = new HashMap<Integer, UploadedLogTail>();
      for (int i = 0; i < results.size(); i++) {
        final int partitionId = continuingPartitions.get(i).partitionId();
        awaitProbe(results.get(i)).ifPresent(tail -> tails.put(partitionId, tail));
      }
      LOG.info("Uploaded log tails past the last backups: {}", tails);
      return tails;
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while reading the uploaded logs", e);
    } finally {
      executor.shutdownNow();
    }
  }

  /**
   * The log tail uploaded past the last backup of the partition's latest range, if it reaches
   * beyond that backup's checkpoint and a marker taken with the backup's partition count follows
   * the backup. Restoring a marker taken with another partition count would wipe the partitions the
   * backup does not hold, so the resolver only restores the tail up to markers taken with the
   * backup's count. That count comes from the backup's descriptor rather than the group's: the
   * group may have been scaled up since, and a standalone restore is only given the configured
   * count, which a dynamic scale-up does not change.
   *
   * <p>The tail must hold every entry without a gap from an object holding the backup's checkpoint
   * record, which a partition uploads from both a streaming backup and a legacy backup it switched
   * to uploads after: through its latest record, or, if an entry is missing in between, up to the
   * last record before the first missing entry after the checkpoint, so a marker before the gap is
   * still restored. Checking from the checkpoint record rather than the record after it also proves
   * entries without records in between, such as a configuration entry right after the checkpoint.
   * An entry missing before the restored marker would only fail the restore while streaming, after
   * it wiped the partitions. An invalid object that no valid one replaces fails the validation
   * instead of being taken for a gap, as it may hold the entries. So does a tail whose history
   * manifest is missing or corrupt, as the restore cannot follow its lineage; a partition that
   * uploaded nothing past the checkpoint needs no manifest.
   */
  private Optional<UploadedLogTail> uploadedLogTail(
      final BackupStore store, final BackupLogView logView, final BackupMetadata metadata)
      throws InterruptedException, ExecutionException {
    final int partitionId = metadata.partitionId();
    final long rangeEndBackupId = metadata.ranges().getLast().end();
    final var descriptor =
        awaitTailLookup(
                () ->
                    store.list(
                        new BackupIdentifierWildcardImpl(
                            Optional.empty(),
                            Optional.of(partitionId),
                            CheckpointPattern.of(rangeEndBackupId))))
            .stream()
            .filter(status -> status.statusCode() == BackupStatusCode.COMPLETED)
            .findAny()
            .flatMap(BackupStatus::descriptor);
    if (descriptor.isEmpty()) {
      return Optional.empty();
    }
    final int backupPartitionCount = descriptor.get().numberOfPartitions();
    if (!RestorePointResolver.hasMarkerAfterLatestRangeTakenWith(metadata, backupPartitionCount)) {
      LOG.info(
          "Not restoring partition {} past backup {}: no marker after it was taken with its {} partitions",
          partitionId,
          rangeEndBackupId,
          backupPartitionCount);
      return Optional.empty();
    }
    final var source =
        TailLogSource.resolve(partitionId, rangeEndBackupId, metadata, descriptor.get());
    if (source.isEmpty()) {
      return Optional.empty();
    }
    final long snapshotIndex =
        descriptor
            .get()
            .snapshotId()
            .map(FileBasedSnapshotId::ofFileName)
            .filter(Parsed.class::isInstance)
            .map(parsed -> parsed.getOrThrow().getIndex())
            .orElse(0L);
    final var logId = source.get().logId();
    final var historyId = source.get().historyId();
    final var latestSegment = logView.latestSegmentWithRecords(logId, historyId, snapshotIndex);
    final long checkpointPosition = descriptor.get().checkpointPosition();
    if (latestSegment.isEmpty()) {
      return Optional.empty();
    }
    final long latestUploadedPosition =
        latestSegment.get().footer().positions().orElseThrow().last();
    if (latestUploadedPosition <= checkpointPosition) {
      return Optional.empty();
    }
    final long latestUploadedIndex = latestSegment.get().footer().indices().last();
    // the checkpoint's record is held at or after the snapshot's index, so no earlier object is
    // read
    final long walkStartIndex = Math.min(latestUploadedIndex, Math.max(1L, snapshotIndex));
    final long tailPosition;
    if (logView.hasContiguousCoverageBackTo(
        logId, historyId, walkStartIndex, latestUploadedIndex, checkpointPosition)) {
      tailPosition = latestUploadedPosition;
    } else {
      final var contiguousPosition =
          logView.contiguousPositionFrom(
              logId, historyId, walkStartIndex, checkpointPosition, latestUploadedIndex);
      if (contiguousPosition.isEmpty()) {
        LOG.warn(
            "Not restoring partition {} past backup {}: its log uploaded up to position {} misses entries right after the backup's checkpoint at position {}",
            partitionId,
            rangeEndBackupId,
            latestUploadedPosition,
            checkpointPosition);
        return Optional.empty();
      }
      tailPosition = contiguousPosition.getAsLong();
      LOG.warn(
          "Restoring partition {} past backup {} at most up to position {}: its log uploaded up to position {} misses entries after it",
          partitionId,
          rangeEndBackupId,
          tailPosition,
          latestUploadedPosition);
    }
    // the restore streams the tail along the history's lineage, so a missing or corrupt history
    // manifest fails the validation rather than the restore after it wiped the partitions
    logView.resolveLineage(logId, historyId, latestUploadedIndex);
    return Optional.of(new UploadedLogTail(rangeEndBackupId, tailPosition, backupPartitionCount));
  }

  /**
   * Issues a backup store lookup for a tail probe once one of {@link #tailLookupPermits} is free,
   * which the lookup holds until the store completes it, and waits for its result. If the probe is
   * interrupted, as at the deadline, it stops waiting, but the lookup keeps its permit until it
   * completes.
   */
  private <T> T awaitTailLookup(final Supplier<CompletableFuture<T>> lookup)
      throws InterruptedException, ExecutionException {
    tailLookupPermits.acquire();
    final CompletableFuture<T> pending;
    try {
      pending = lookup.get();
      pending.whenComplete((result, failure) -> tailLookupPermits.release());
    } catch (final RuntimeException e) {
      tailLookupPermits.release();
      throw e;
    }
    return pending.get();
  }

  private Optional<UploadedLogTail> awaitProbe(final Future<Optional<UploadedLogTail>> probe)
      throws InterruptedException {
    if (probe.isCancelled()) {
      throw new InvalidState(
          Reason.BACKUP_STORE_UNAVAILABLE,
          "Timed out after %s resolving backups while reading the logs uploaded past the last backups"
              .formatted(BACKUP_RESOLUTION_TIMEOUT));
    }
    try {
      return probe.get();
    } catch (final ExecutionException e) {
      // a failed store request fails the probe with the request's own ExecutionException
      final var cause =
          e.getCause() instanceof final ExecutionException failedRequest
              ? failedRequest.getCause()
              : e.getCause();
      throw resolutionFailure(cause);
    }
  }

  private List<BackupMetadata> loadMetadataForPartitions(
      final int firstPartition, final int lastPartition, final Instant deadline) {
    final var store =
        requireNonNull(backupStore, "Backup store must be configured to load backups");
    final var metadataByPartition =
        awaitResult(
            FuturesUtil.parTraverse(
                IntStream.rangeClosed(firstPartition, lastPartition).boxed().toList(),
                partition ->
                    store
                        .loadBackupMetadata(partition)
                        .thenApply(
                            optBytes -> optBytes.flatMap(bytes -> parseMetadata(partition, bytes)))
                        .thenApply(metadata -> Map.entry(partition, metadata))),
            deadline);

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

  private long remainingMillis(final Instant deadline) {
    return Math.max(0, Duration.between(clock.instant(), deadline).toMillis());
  }

  private <T> T awaitResult(final CompletableFuture<T> future, final Instant deadline) {
    try {
      return future.get(remainingMillis(deadline), TimeUnit.MILLISECONDS);
    } catch (final ExecutionException e) {
      throw resolutionFailure(e.getCause());
    } catch (final TimeoutException e) {
      future.cancel(true);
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
    if (findCause(failure, JsonProcessingException.class).isPresent()) {
      return Reason.BACKUPS_INCONSISTENT;
    }
    // A corrupt or mismatched uploaded log is not repaired by retrying, unlike a failing store
    if (findCause(failure, BackupLogException.class)
        .filter(logFailure -> !logFailure.isStoreFailure())
        .isPresent()) {
      return Reason.BACKUPS_INCONSISTENT;
    }
    return Reason.BACKUP_STORE_UNAVAILABLE;
  }

  private static <T extends Throwable> Optional<T> findCause(
      final @Nullable Throwable failure, final Class<T> type) {
    final Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Throwable current = failure;
        current != null && seen.add(current);
        current = current.getCause()) {
      if (type.isInstance(current)) {
        return Optional.of(type.cast(current));
      }
    }
    return Optional.empty();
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
