/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.BackupMetadata.CheckpointEntry;
import io.camunda.zeebe.backup.common.BackupMetadata.RangeEntry;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.restore.RestoreFailure.InvalidState;
import io.camunda.zeebe.restore.RestoreFailure.Reason;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Queue;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class RestorePointResolver {

  private static final Logger LOG = LoggerFactory.getLogger(RestorePointResolver.class);

  /**
   * Figures out which backups are required for a globally consistent restore that fits the given
   * criteria.
   *
   * @param metadataByPartition the backup metadata for each partition, keyed by partition id
   * @param from the starting timestamp to consider for finding checkpoints, or {@code null} if no
   *     specific starting timestamp is required
   * @param to when provided, the {@link RestorableBackups#globalCheckpointId()} will be as close as
   *     possible. If not provided, {@link RestorableBackups#globalCheckpointId()} will be the
   *     latest common checkpoint.
   * @param exportedPositions the exported position to consider for finding checkpoints, or {@code
   *     null} if no specific position is required
   * @return a {@link RestorableBackups} object containing the required backups for restoration
   */
  public static @NonNull RestorableBackups resolve(
      @NonNull final List<BackupMetadata> metadataByPartition,
      @Nullable final Instant from,
      @Nullable final Instant to,
      @Nullable final Map<Integer, Long> exportedPositions) {
    return resolve(metadataByPartition, from, to, exportedPositions, null);
  }

  /**
   * Like {@link #resolve(List, Instant, Instant, Map)}, but a partition can also be restored to a
   * marker checkpoint after the last backup of a range, up to the position its uploaded log tail
   * covers. Only the range that ends at the tail's backup is extended, up to the first backup, or
   * marker that is uncovered or was taken with another partition count than the backup, after it.
   * Markers that recorded no partition count are never restored to past the backup, but do not end
   * the range either.
   *
   * @param uploadedLogTails the uploaded log tail past the last backup of each partition, by
   *     partition id, or {@code null} if no log is uploaded continuously
   */
  public static @NonNull RestorableBackups resolve(
      @NonNull final List<BackupMetadata> metadataByPartition,
      @Nullable final Instant from,
      @Nullable final Instant to,
      @Nullable final Map<Integer, Long> exportedPositions,
      @Nullable final Map<Integer, UploadedLogTail> uploadedLogTails) {
    LOG.atDebug().log(
        "Resolving restore point with from={}, to={}, exportedPositions={}, uploadedLogTails={}",
        from,
        to,
        exportedPositions,
        uploadedLogTails);
    final var restorableRanges =
        findRestorableRangesForPartitions(
            metadataByPartition, from, exportedPositions, uploadedLogTails);
    final var commonCheckpoint = findCommonCheckpoint(restorableRanges, exportedPositions, to);
    final var restorableBackups = findRequiredBackups(commonCheckpoint, from, exportedPositions);
    LOG.atDebug().log(
        "Resolved restore point with globalCheckpointId={}",
        restorableBackups.globalCheckpointId());
    return restorableBackups;
  }

  /**
   * Finds all backup-type checkpoints that are required to cover the common checkpoint, only in the
   * range each partition restores to it from.
   */
  private static @NonNull RestorableBackups findRequiredBackups(
      final CommonCheckpoint common,
      final @Nullable Instant from,
      final @Nullable Map<Integer, Long> exportedPositions) {
    final var commonCheckpoint = common.checkpointId();
    LOG.atDebug().log(
        "Finding restorable backups with commonCheckpoint={}, partitionCount={}",
        commonCheckpoint,
        common.restorePoints().size());
    final var partitions = new HashMap<Integer, PartitionRestore>();
    for (final var partitionRestorePoint : common.restorePoints()) {
      final var restorableCheckpoints = partitionRestorePoint.range();
      final var partitionId = restorableCheckpoints.partitionId();
      final var backups = new ArrayList<CheckpointEntry>();
      for (final var checkpoint : restorableCheckpoints.checkpoints()) {
        if (checkpoint.checkpointType().shouldCreateBackup()) {
          verifyBackupContiguity(checkpoint, backups);
          backups.add(checkpoint);
          if (checkpoint.checkpointId() >= commonCheckpoint) {
            // Found the last required backup that contains the common checkpoint
            LOG.atTrace()
                .addKeyValue("partition", partitionId)
                .log("Reached commonCheckpoint at checkpointId={}", checkpoint.checkpointId());
            break;
          }
        }
      }
      final var restorePoint = partitionRestorePoint.entry();
      final var uploadedLogTail = restorableCheckpoints.uploadedLogTail();
      if (backups.getLast().checkpointId() < commonCheckpoint
          && !isCoveredTrailingMarker(backups.getLast(), restorePoint, uploadedLogTail)) {
        throw new InvalidState(
            Reason.BACKUPS_INCONSISTENT,
            String.format(
                "Last restorable backup %d for partition %d does not cover the common checkpoint %d",
                backups.getLast().checkpointId(), partitionId, commonCheckpoint));
      }
      discardUnnecessaryBackups(
          backups,
          commonCheckpoint,
          from,
          exportedPositions != null ? exportedPositions.get(partitionId) : null);
      LOG.atDebug()
          .addKeyValue("partition", partitionId)
          .log("Found required backups: requiredBackups={}", backups.size());
      verifyLogCanEndAtRestorePoint(partitionId, backups, restorePoint, uploadedLogTail);
      partitions.put(
          partitionId,
          new PartitionRestore(
              backups.stream()
                  .map(CheckpointEntry::checkpointId)
                  .collect(Collectors.toCollection(TreeSet::new)),
              OptionalLong.of(restorePoint.checkpointPosition())));
    }
    return new RestorableBackups(commonCheckpoint, partitions);
  }

  /**
   * Discards backups that are not necessary for restoring. A backup is not necessary if it is from
   * before the {@code from} timestamp or before the exported position. Retains at least one backup
   * at or before the common checkpoint, even if it is unnecessary according to these rules. If both
   * {@code from} and {@code exportedPosition} are provided, we only trim based on {@code from}
   * because the user specifically requested it.
   */
  private static void discardUnnecessaryBackups(
      final ArrayList<CheckpointEntry> backups,
      final long commonCheckpoint,
      final @Nullable Instant from,
      final @Nullable Long exportedPosition) {
    // For 'from': remove all backups whose timestamp is before 'from'.
    if (from != null) {
      discardUnnecessaryBackupsBeforeTimestamp(backups, commonCheckpoint, from, exportedPosition);
    }

    // For 'exportedPosition': keep the last backup whose position is below exportedPosition and
    // remove everything before it.
    else if (exportedPosition != null) {
      discardUnnecessaryBackupsBelowExporterPosition(backups, exportedPosition);
    }
  }

  /**
   * Retains the last backup whose position is below the exported position. Discards all previous
   * backups because they are not needed for resuming exporting after restore.
   */
  private static void discardUnnecessaryBackupsBelowExporterPosition(
      final ArrayList<CheckpointEntry> backups, final @NonNull Long exportedPosition) {
    final var lastBeforeExported =
        lastBackupAtOrBefore(backups, CheckpointEntry::checkpointPosition, exportedPosition);
    if (lastBeforeExported > 0) {
      backups.subList(0, lastBeforeExported).clear();
    }
  }

  /**
   * Removes all backups before the given timestamp, except the last one at or before the common
   * checkpoint. The restore starts from the first remaining backup's snapshot, which must not be
   * ahead of the common checkpoint, and so cannot be the one of a backup after a marker. Throws if
   * the exported position is not covered by the remaining backups.
   */
  private static void discardUnnecessaryBackupsBeforeTimestamp(
      final ArrayList<CheckpointEntry> backups,
      final long commonCheckpoint,
      final @NonNull Instant from,
      final @Nullable Long exportedPosition) {
    final var lastAtCommonCheckpoint =
        lastBackupAtOrBefore(backups, CheckpointEntry::checkpointId, commonCheckpoint);
    var firstRetained = 0;
    while (firstRetained < lastAtCommonCheckpoint
        && backups.get(firstRetained).checkpointTimestamp().isBefore(from)) {
      firstRetained++;
    }
    backups.subList(0, firstRetained).clear();
    if (exportedPosition != null && backups.getFirst().checkpointPosition() > exportedPosition) {
      throw new InvalidState(
          Reason.RESTORE_POINT_UNAVAILABLE,
          String.format(
              "After discarding backups before %s, the exporter position %d is not covered by the first remaining backup %s",
              from, exportedPosition, backups.getFirst()));
    }
  }

  /**
   * The index of the last of the given backups, in ascending order, whose {@code key} is at most
   * {@code bound}, or -1 if none is.
   */
  private static int lastBackupAtOrBefore(
      final List<CheckpointEntry> backups,
      final ToLongFunction<CheckpointEntry> key,
      final long bound) {
    var last = -1;
    while (last + 1 < backups.size() && key.applyAsLong(backups.get(last + 1)) <= bound) {
      last++;
    }
    return last;
  }

  /**
   * Whether the restore point is a marker after the last backup that the uploaded log tail past
   * that backup covers, so the restored log continues past the backup's checkpoint up to it.
   */
  private static boolean isCoveredTrailingMarker(
      final CheckpointEntry lastBackup,
      final CheckpointEntry restorePoint,
      final @Nullable UploadedLogTail uploadedLogTail) {
    return uploadedLogTail != null
        && uploadedLogTail.rangeEndBackupId() == lastBackup.checkpointId()
        && restorePoint.checkpointId() > lastBackup.checkpointId()
        && restorePoint.checkpointPosition() > lastBackup.checkpointPosition()
        && continuesTail(restorePoint, uploadedLogTail);
  }

  /**
   * Whether the uploaded log tail can continue the restored log up to {@code checkpoint}: a marker
   * it covers, taken while the group had exactly the partitions of the backup the tail continues. A
   * marker taken after a scale-up would wipe the partitions the backup does not hold, and one that
   * recorded no partition count, as while scaling or on an older broker, cannot prove otherwise.
   * Since partitions are never removed, a later marker taken with the backup's partition count
   * still proves that the group had no other partitions up to it.
   */
  private static boolean continuesTail(
      final CheckpointEntry checkpoint, final UploadedLogTail uploadedLogTail) {
    return isMarkerTakenWith(checkpoint, uploadedLogTail.numberOfPartitions())
        && checkpoint.checkpointPosition() <= uploadedLogTail.latestUploadedPosition();
  }

  private static boolean isMarkerTakenWith(
      final CheckpointEntry checkpoint, final int numberOfPartitions) {
    return !checkpoint.checkpointType().shouldCreateBackup()
        && checkpoint.numberOfPartitions().equals(OptionalInt.of(numberOfPartitions));
  }

  /**
   * Whether {@code checkpoint} is a marker that recorded no partition count, as one taken while
   * scaling or by a broker before 8.11. It cannot be restored to past a backup, but a later marker
   * that recorded one still can.
   */
  private static boolean isUncountedMarker(final CheckpointEntry checkpoint) {
    return !checkpoint.checkpointType().shouldCreateBackup()
        && checkpoint.numberOfPartitions().isEmpty();
  }

  /**
   * Sanity check that the partition's restored log can end at the restore point. The log starts at
   * the first backup's snapshot and continues past the second to last backup, so the restore point
   * must be after that backup, or be the only backup itself, whose snapshot can be ahead of any
   * earlier position. It ends at the last backup, or at a marker after it that the uploaded log
   * tail covers.
   */
  private static void verifyLogCanEndAtRestorePoint(
      final int partitionId,
      final List<CheckpointEntry> backups,
      final CheckpointEntry restorePoint,
      final @Nullable UploadedLogTail uploadedLogTail) {
    final var position = restorePoint.checkpointPosition();
    final var lastBackupPosition = backups.getLast().checkpointPosition();
    final var lowestPosition =
        backups.size() == 1
            ? lastBackupPosition
            : backups.get(backups.size() - 2).checkpointPosition() + 1;
    final var highestPosition =
        isCoveredTrailingMarker(backups.getLast(), restorePoint, uploadedLogTail)
            ? position
            : lastBackupPosition;
    if (position < lowestPosition || position > highestPosition) {
      throw new InvalidState(
          Reason.RESTORE_POINT_UNAVAILABLE,
          String.format(
              "Cannot restore partition %d up to checkpoint %d at position %d: it must be in [%d, %d], where a log restored from backups %s can end",
              partitionId,
              restorePoint.checkpointId(),
              position,
              lowestPosition,
              highestPosition,
              backups.stream().map(CheckpointEntry::checkpointId).toList()));
    }
  }

  /**
   * Sanity check that the backups are actually contiguous. This should already be the case because
   * they are all from the same range, but it doesn't hurt to double-check. Streaming-layout backups
   * record explicit range contiguity independently of their standalone {@code firstLogPosition}
   * snapshot boundary, so explicit contiguity is honored while legacy backups retain strict
   * boundary checking.
   */
  private static void verifyBackupContiguity(
      @NonNull final CheckpointEntry checkpoint,
      @NonNull final List<CheckpointEntry> previousBackups) {
    if (previousBackups.isEmpty() || checkpoint.isExplicitlyContiguous()) {
      return;
    }

    final var firstLogPosition = checkpoint.getFirstLogPositionOrDefault();
    final var previousBackup = previousBackups.getLast();
    final var previousBackupPosition = previousBackup.checkpointPosition();
    if (firstLogPosition > previousBackupPosition + 1) {
      throw new InvalidState(
          Reason.BACKUPS_INCONSISTENT,
          String.format(
              "Unexpected data gaps between backup %s with first log position %d and backup %s with checkpoint position %d",
              checkpoint.checkpointId(),
              checkpoint.checkpointPosition(),
              previousBackup.checkpointId(),
              previousBackupPosition));
    }
  }

  /**
   * Finds, for each partition, the checkpoints of every range that starts from the given timestamp
   * or exported position.
   */
  private static @NonNull List<PartitionRanges> findRestorableRangesForPartitions(
      @NonNull final List<BackupMetadata> metadataByPartition,
      @Nullable final Instant from,
      @Nullable final Map<Integer, Long> exportedPositions,
      @Nullable final Map<Integer, UploadedLogTail> uploadedLogTails) {
    return metadataByPartition.stream()
        .map(
            entry -> {
              final var exportedPosition =
                  exportedPositions != null ? exportedPositions.get(entry.partitionId()) : null;
              final var uploadedLogTail =
                  uploadedLogTails != null ? uploadedLogTails.get(entry.partitionId()) : null;
              return findRestorableRangesForPartition(
                  from, exportedPosition, uploadedLogTail, entry);
            })
        .toList();
  }

  /**
   * For a given partition, finds the checkpoints of every range that starts from the given
   * timestamp or exported position. Ranges may overlap by position, so more than one can fit.
   */
  private static @NonNull PartitionRanges findRestorableRangesForPartition(
      @Nullable final Instant from,
      @Nullable final Long exportedPosition,
      @Nullable final UploadedLogTail uploadedLogTail,
      @NonNull final BackupMetadata metadata) {
    final var ranges =
        findRestorableRanges(from, exportedPosition, uploadedLogTail, metadata).stream()
            .map(
                range ->
                    new RestorableCheckpoints(
                        metadata.partitionId(),
                        findRestorableCheckpointsInRange(metadata, range),
                        range.uploadedLogTail()))
            .toList();
    return new PartitionRanges(metadata.partitionId(), ranges);
  }

  /**
   * Finds the common checkpoint closest to the given timestamp for all partitions. If no timestamp
   * is provided, uses the latest common checkpoint. Considers the checkpoints of every fitting
   * range of each partition, so a checkpoint of a later overlapping range is not missed.
   */
  private static CommonCheckpoint findCommonCheckpoint(
      @NonNull final List<PartitionRanges> allRestorableRanges,
      @Nullable final Map<Integer, Long> exportedPositions,
      @Nullable final Instant to) {
    LOG.atDebug().log(
        "Finding common checkpoint closest to {} which covers exported positions {}",
        to,
        exportedPositions);
    final var firstPartitionCheckpoints = allRestorableRanges.getFirst().checkpointsById();
    final Queue<CheckpointEntry> candidates;
    if (to == null) {
      candidates = new LinkedBlockingDeque<>(firstPartitionCheckpoints.descendingMap().values());
    } else {
      candidates =
          firstPartitionCheckpoints.values().stream()
              .sorted(
                  Comparator.comparing(o -> Duration.between(to, o.checkpointTimestamp()).abs()))
              .collect(Collectors.toCollection(LinkedBlockingDeque::new));
    }
    LOG.atTrace().log("Evaluating {} candidates", candidates.size());
    CheckpointEntry candidate;
    while ((candidate = candidates.poll()) != null) {
      LOG.atTrace().log("Evaluating common checkpoint candidate {}", candidate.checkpointId());
      final var restorePoints = new ArrayList<PartitionRestorePoint>();
      boolean missing = false;
      for (final var partitionRanges : allRestorableRanges) {
        final var exportedPosition =
            exportedPositions != null ? exportedPositions.get(partitionRanges.partitionId()) : null;
        final var restorePoint =
            findRestorePointForCandidate(
                partitionRanges, candidate.checkpointId(), exportedPosition);
        if (restorePoint == null) {
          missing = true;
          break;
        }
        restorePoints.add(restorePoint);
      }
      if (!missing) {
        LOG.atDebug().log("Found common checkpoint {}", candidate.checkpointId());
        return new CommonCheckpoint(candidate.checkpointId(), restorePoints);
      }
    }
    throw new InvalidState(
        Reason.RESTORE_POINT_UNAVAILABLE,
        "Could not find common checkpoint across partitions. Restorable checkpoint count per partition: %s"
            .formatted(
                allRestorableRanges.stream()
                    .collect(
                        Collectors.toMap(
                            PartitionRanges::partitionId, pr -> pr.checkpointsById().size()))));
  }

  /**
   * Returns the first of the partition's ranges that can be restored to the candidate checkpoint,
   * with the partition's entry for it, or null if none can.
   */
  private static @Nullable PartitionRestorePoint findRestorePointForCandidate(
      final PartitionRanges partitionRanges,
      final long candidateId,
      @Nullable final Long exportedPosition) {
    for (final var range : partitionRanges.ranges()) {
      final var entry = findEntryForCandidate(range, candidateId, exportedPosition);
      if (entry != null) {
        return new PartitionRestorePoint(range, entry);
      }
    }
    return null;
  }

  /**
   * Returns the partition's entry for the candidate checkpoint, or null if the partition cannot be
   * restored to it.
   */
  private static @Nullable CheckpointEntry findEntryForCandidate(
      final RestorableCheckpoints restorableCheckpoints,
      final long candidateId,
      @Nullable final Long exportedPosition) {
    final var entry = findCheckpointInfo(restorableCheckpoints.checkpoints(), candidateId);
    final String reason;
    if (entry == null) {
      reason = "is not found";
    } else if (!restorableCheckpoints.hasBackupUpTo(candidateId)) {
      reason = "has no backup at or before it to restore from";
    } else if (exportedPosition != null && entry.checkpointPosition() < exportedPosition) {
      reason =
          "has checkpoint position %d, below the required exported position %d"
              .formatted(entry.checkpointPosition(), exportedPosition);
    } else {
      return entry;
    }
    LOG.atTrace()
        .addKeyValue("partition", restorableCheckpoints.partitionId())
        .log("Candidate checkpoint {} {}", candidateId, reason);
    return null;
  }

  /**
   * Finds the checkpoints the given range can be restored to: those from its start through its end
   * by checkpoint ID, sliced from the partition's checkpoints sorted by ID, so a range never
   * examines or holds the checkpoints of another one. The end is the range's last backup, or a
   * marker after it that the range's uploaded log tail covers; markers past the last backup must
   * also {@link #continuesTail continue} the tail. A marker before the range's first backup cannot
   * be restored from the range, as that backup's snapshot can be ahead of the marker, and a backup
   * after a verified gap starts a new range even if its first log position precedes the previous
   * backup's position, so that backup must not be pulled across the gap. Checkpoints whose position
   * lies outside the range's log are left out as well.
   */
  private static @NonNull List<CheckpointEntry> findRestorableCheckpointsInRange(
      @NonNull final BackupMetadata metadata, @NonNull final RestorableRange restorableRange) {
    final var start = restorableRange.start();
    final var end = restorableRange.end();
    final var uploadedLogTail = restorableRange.uploadedLogTail();
    final var checkpoints = metadata.checkpoints();
    final var inRange =
        checkpoints.subList(
            indexOfCheckpoint(checkpoints, start.checkpointId()),
            indexOfCheckpoint(checkpoints, end.checkpointId()) + 1);
    return inRange.stream()
        .filter(
            checkpoint ->
                checkpoint.checkpointPosition() >= start.getFirstLogPositionOrDefault()
                    && checkpoint.checkpointPosition() <= end.checkpointPosition()
                    && (uploadedLogTail == null
                        || checkpoint.checkpointId() <= uploadedLogTail.rangeEndBackupId()
                        || continuesTail(checkpoint, uploadedLogTail)))
        .toList();
  }

  /**
   * Finds the ranges that fit the given {@code from} and {@code exportedPosition} criteria, in the
   * order of the partition's ranges, each restored from its first backup whose log covers the
   * exported position. Throws if none does. A range ends at its last backup, or at the last marker
   * after it that the uploaded log tail past that backup covers.
   */
  private static @NonNull List<RestorableRange> findRestorableRanges(
      @Nullable final Instant from,
      @Nullable final Long exportedPosition,
      @Nullable final UploadedLogTail uploadedLogTail,
      @NonNull final BackupMetadata metadata) {
    final Long effectiveExportedPosition = effectiveExportedPosition(exportedPosition);
    LOG.atDebug()
        .addKeyValue("partition", metadata.partitionId())
        .log(
            "Finding restorable range covering {} and exported position {} in {} available ranges",
            from,
            effectiveExportedPosition,
            metadata.ranges().size());
    final List<RestorableRange> ranges =
        metadata.ranges().stream()
            .<RestorableRange>mapMulti(
                (range, consumer) -> {
                  final var startInfo = findCheckpointInfo(metadata.checkpoints(), range.start());
                  final var endInfo = findCheckpointInfo(metadata.checkpoints(), range.end());
                  if (startInfo == null || endInfo == null) {
                    throw new InvalidState(
                        Reason.BACKUPS_INCONSISTENT,
                        "Could not find checkpoint info for range %s in partition %d. Number of available checkpoints: %d"
                            .formatted(
                                range, metadata.partitionId(), metadata.checkpoints().size()));
                  }
                  final var rangeTail =
                      uploadedLogTail != null && uploadedLogTail.rangeEndBackupId() == range.end()
                          ? uploadedLogTail
                          : null;
                  final var effectiveEnd = effectiveRangeEnd(metadata, endInfo, rangeTail);
                  final var restoreStart =
                      restoreStart(
                          metadata.checkpoints(),
                          startInfo,
                          endInfo,
                          from,
                          effectiveExportedPosition);
                  if (restoreStart == null) {
                    LOG.atInfo()
                        .addKeyValue("partition", metadata.partitionId())
                        .log(
                            "Skipping range [{}, {}] because none of its backups covers required exported position {}, or the first one that does is taken after requested time {}",
                            range.start(),
                            range.end(),
                            effectiveExportedPosition,
                            from);
                    return;
                  }
                  // Backups are stamped when confirmed, markers when taken, so a marker taken while
                  // the range's last backup was uploaded is stamped before it. Continuing the range
                  // must not end it earlier than its last backup.
                  final var endTimestamp =
                      latest(endInfo.checkpointTimestamp(), effectiveEnd.checkpointTimestamp());
                  if (from != null && endTimestamp.isBefore(from)) {
                    LOG.atInfo()
                        .addKeyValue("partition", metadata.partitionId())
                        .log(
                            "Skipping range [{}, {}] because it ends at {}, before requested time {}",
                            range.start(),
                            range.end(),
                            endTimestamp,
                            from);
                    return;
                  }
                  if (effectiveExportedPosition != null
                      && effectiveEnd.checkpointPosition() < effectiveExportedPosition) {
                    LOG.atInfo()
                        .addKeyValue("partition", metadata.partitionId())
                        .log(
                            "Skipping range [{}, {}] because the last log position {} is before the required exported position {}",
                            range.start(),
                            range.end(),
                            effectiveEnd.checkpointPosition(),
                            effectiveExportedPosition);
                    return;
                  }
                  LOG.atDebug()
                      .addKeyValue("partition", metadata.partitionId())
                      .log(
                          "Found restorable range [{}, {}] ending at checkpoint {}",
                          range.start(),
                          range.end(),
                          effectiveEnd.checkpointId());
                  consumer.accept(new RestorableRange(restoreStart, effectiveEnd, rangeTail));
                })
            .toList();
    if (ranges.isEmpty()) {
      throw new InvalidState(
          Reason.RESTORE_POINT_UNAVAILABLE,
          "No usable range found for partition %d with from=%s, exportedPosition=%s. Available ranges: %s"
              .formatted(
                  metadata.partitionId(), from, effectiveExportedPosition, metadata.ranges()));
    }
    return ranges;
  }

  /**
   * Whether a restore could continue the partition's latest range past its last backup with the log
   * uploaded after that backup: {@link #resolve} can start a restore from the range, and the first
   * checkpoint following its last backup that is not a marker without a partition count is a marker
   * taken with at most {@code maxNumberOfPartitions} partitions. Only then can that log change what
   * the partition is restored to, so only then does it have to be read. Which partition count the
   * marker must have been taken with, the last backup's, only that backup's descriptor tells; see
   * {@link #hasMarkerAfterLatestRangeTakenWith}.
   *
   * @param from the lower time bound of the restore, if any
   * @param exportedPosition the partition's exported position, if the restore keeps secondary
   *     storage consistent
   * @param maxNumberOfPartitions the most partitions a backup the restore can continue may hold
   */
  public static boolean mayContinueLatestRange(
      @NonNull final BackupMetadata metadata,
      @Nullable final Instant from,
      @Nullable final Long exportedPosition,
      final int maxNumberOfPartitions) {
    if (metadata.ranges().isEmpty()) {
      return false;
    }
    final var latestRange = metadata.ranges().getLast();
    final var start = findCheckpointInfo(metadata.checkpoints(), latestRange.start());
    final var end = findCheckpointInfo(metadata.checkpoints(), latestRange.end());
    if (start == null
        || end == null
        || restoreStart(
                metadata.checkpoints(),
                start,
                end,
                from,
                effectiveExportedPosition(exportedPosition))
            == null) {
      return false;
    }
    return firstCountedCheckpointAfter(metadata, latestRange)
        .filter(
            next ->
                !next.checkpointType().shouldCreateBackup()
                    && next.numberOfPartitions().orElseThrow() <= maxNumberOfPartitions)
        .isPresent();
  }

  /**
   * Whether the first checkpoint following the last backup of the partition's latest range that is
   * not a marker without a partition count is a marker taken with {@code numberOfPartitions}
   * partitions, the partition count of that backup, so that {@link #resolve} can continue the range
   * to it.
   */
  public static boolean hasMarkerAfterLatestRangeTakenWith(
      @NonNull final BackupMetadata metadata, final int numberOfPartitions) {
    return !metadata.ranges().isEmpty()
        && firstCountedCheckpointAfter(metadata, metadata.ranges().getLast())
            .filter(next -> isMarkerTakenWith(next, numberOfPartitions))
            .isPresent();
  }

  /**
   * The first checkpoint after the last backup of {@code range} that is a backup or a marker that
   * recorded a partition count.
   */
  private static Optional<CheckpointEntry> firstCountedCheckpointAfter(
      @NonNull final BackupMetadata metadata, @NonNull final RangeEntry range) {
    return checkpointsAfter(metadata, range.end()).stream()
        .filter(checkpoint -> !isUncountedMarker(checkpoint))
        .findFirst();
  }

  /**
   * The backup a restore starts the range from {@code start} to {@code end} from, or null if it
   * cannot start one: the range's first backup whose log starts at or before the exported position,
   * if it is taken at or before {@code from}.
   */
  private static @Nullable CheckpointEntry restoreStart(
      @NonNull final List<CheckpointEntry> checkpoints,
      @NonNull final CheckpointEntry start,
      @NonNull final CheckpointEntry end,
      @Nullable final Instant from,
      @Nullable final Long effectiveExportedPosition) {
    final var restoreStart =
        effectiveExportedPosition == null
            ? start
            : firstBackupCoveringExportedPosition(
                checkpoints, start, end, effectiveExportedPosition);
    return restoreStart != null
            && (from == null || !restoreStart.checkpointTimestamp().isAfter(from))
        ? restoreStart
        : null;
  }

  /**
   * An exported position of -1 means nothing has been exported yet, so the backup needs to start
   * from position 1 (the first exportable log entry).
   */
  private static @Nullable Long effectiveExportedPosition(@Nullable final Long exportedPosition) {
    return exportedPosition != null && exportedPosition < 0 ? Long.valueOf(1L) : exportedPosition;
  }

  private static @NonNull Instant latest(
      @NonNull final Instant first, @NonNull final Instant second) {
    return first.isAfter(second) ? first : second;
  }

  /**
   * Returns the first backup of the range from {@code start} to {@code end}, by checkpoint ID,
   * whose log starts at or before {@code exportedPosition}, or null if none does. A later backup of
   * a range can start before an earlier one, for example if it reused an older snapshot, so the
   * range is restored from that backup on, leaving out the earlier backups that cannot resume
   * exporting.
   */
  private static @Nullable CheckpointEntry firstBackupCoveringExportedPosition(
      @NonNull final List<CheckpointEntry> checkpoints,
      @NonNull final CheckpointEntry start,
      @NonNull final CheckpointEntry end,
      final long exportedPosition) {
    if (start.getFirstLogPositionOrDefault() <= exportedPosition) {
      return start;
    }
    final int endIndex = indexOfCheckpoint(checkpoints, end.checkpointId());
    for (int i = indexOfCheckpoint(checkpoints, start.checkpointId()) + 1; i <= endIndex; i++) {
      final var checkpoint = checkpoints.get(i);
      if (checkpoint.checkpointType().shouldCreateBackup()
          && checkpoint.getFirstLogPositionOrDefault() <= exportedPosition) {
        return checkpoint;
      }
    }
    return null;
  }

  /**
   * The last checkpoint the range ending at {@code rangeEnd} can be restored to: {@code rangeEnd}
   * itself, or the last of the markers following it that {@link #continuesTail continue} the
   * uploaded log tail past it, up to the next backup or the first other marker that does not.
   * Markers that recorded no partition count are passed over: they are not restored to, but a later
   * marker can be.
   */
  private static @NonNull CheckpointEntry effectiveRangeEnd(
      @NonNull final BackupMetadata metadata,
      @NonNull final CheckpointEntry rangeEnd,
      @Nullable final UploadedLogTail uploadedLogTail) {
    if (uploadedLogTail == null) {
      return rangeEnd;
    }
    var effectiveEnd = rangeEnd;
    for (final var checkpoint : checkpointsAfter(metadata, rangeEnd.checkpointId())) {
      if (isUncountedMarker(checkpoint)) {
        continue;
      }
      if (!continuesTail(checkpoint, uploadedLogTail)) {
        break;
      }
      effectiveEnd = checkpoint;
    }
    return effectiveEnd;
  }

  /** Binary search for a checkpoint entry in a sorted list of checkpoint entries. */
  private static @Nullable CheckpointEntry findCheckpointInfo(
      @NonNull final List<CheckpointEntry> list, final long checkpointId) {
    final int index = indexOfCheckpoint(list, checkpointId);
    return index >= 0 ? list.get(index) : null;
  }

  /**
   * Binary search for the index of a checkpoint in a list sorted by checkpoint ID, or -1 if it is
   * not found.
   */
  private static int indexOfCheckpoint(
      @NonNull final List<CheckpointEntry> list, final long checkpointId) {
    final int index = indexAfter(list, checkpointId) - 1;
    return index >= 0 && list.get(index).checkpointId() == checkpointId ? index : -1;
  }

  private static List<CheckpointEntry> checkpointsAfter(
      final BackupMetadata metadata, final long id) {
    final var checkpoints = metadata.checkpoints();
    return checkpoints.subList(indexAfter(checkpoints, id), checkpoints.size());
  }

  /**
   * The first checkpoint with a greater ID, or the list size. The metadata mirror appends
   * increasing IDs and reloads in ID order, not timestamp order.
   */
  private static int indexAfter(final List<CheckpointEntry> list, final long id) {
    int low = 0;
    int high = list.size();
    while (low < high) {
      final int mid = (low + high) >>> 1;
      if (list.get(mid).checkpointId() <= id) {
        low = mid + 1;
      } else {
        high = mid;
      }
    }
    return low;
  }

  /**
   * The last confirmed backup of a partition's latest range and the highest record position of the
   * log uploaded after it, which a restore can continue the backup's log up to.
   *
   * @param rangeEndBackupId the id of the backup that ends the range whose uploaded log was read
   * @param latestUploadedPosition the highest record position uploaded after that backup, with
   *     every entry from the backup's checkpoint up to it
   * @param numberOfPartitions the partition count of that backup, which a marker the log is
   *     restored up to must have been taken with
   */
  public record UploadedLogTail(
      long rangeEndBackupId, long latestUploadedPosition, int numberOfPartitions) {}

  /**
   * @param start the backup the range is restored from: its first backup, or the first one whose
   *     log covers the required exported position
   * @param end the last checkpoint of the range: its last backup, or a marker after it that the
   *     uploaded log tail covers
   * @param uploadedLogTail the uploaded log tail past the range's last backup, if it extends the
   *     range
   */
  public record RestorableRange(
      @NonNull CheckpointEntry start,
      @NonNull CheckpointEntry end,
      @Nullable UploadedLogTail uploadedLogTail) {}

  /**
   * @param checkpoints the partition's checkpoints that can be restored, in ascending order
   * @param uploadedLogTail the uploaded log tail past the last backup of the checkpoints' range, if
   *     it extends the range
   */
  public record RestorableCheckpoints(
      int partitionId,
      @NonNull List<CheckpointEntry> checkpoints,
      @Nullable UploadedLogTail uploadedLogTail) {

    /**
     * Whether a backup at or before the given checkpoint can be restored from. A restore starts
     * from a backup's snapshot, which can be ahead of a marker taken before that backup.
     */
    boolean hasBackupUpTo(final long checkpointId) {
      for (final var checkpoint : checkpoints) {
        if (checkpoint.checkpointType().shouldCreateBackup()) {
          return checkpoint.checkpointId() <= checkpointId;
        }
      }
      return false;
    }
  }

  /**
   * @param ranges the checkpoints of each of the partition's ranges that fit the criteria, in the
   *     order of the partition's ranges
   */
  private record PartitionRanges(int partitionId, List<RestorableCheckpoints> ranges) {

    /** The checkpoints of all ranges by checkpoint ID; overlapping ranges share checkpoints. */
    TreeMap<Long, CheckpointEntry> checkpointsById() {
      final var checkpoints = new TreeMap<Long, CheckpointEntry>();
      ranges.forEach(
          range ->
              range
                  .checkpoints()
                  .forEach(checkpoint -> checkpoints.put(checkpoint.checkpointId(), checkpoint)));
      return checkpoints;
    }
  }

  /**
   * @param range the checkpoints of the range the partition is restored from, never joined with
   *     another range across a verified gap
   * @param entry the common checkpoint as the partition recorded it
   */
  private record PartitionRestorePoint(RestorableCheckpoints range, CheckpointEntry entry) {}

  /**
   * @param checkpointId the checkpoint every partition is restored to, a backup or a marker
   * @param restorePoints the range and entry each partition is restored to it with, in partition
   *     order
   */
  private record CommonCheckpoint(long checkpointId, List<PartitionRestorePoint> restorePoints) {}

  /**
   * @param globalCheckpointId the checkpoint every partition is restored to, a backup or a marker
   * @param partitions what each partition is restored from, by partition id. Its restored log ends
   *     at the global checkpoint as the partition recorded it.
   */
  public record RestorableBackups(
      long globalCheckpointId, Map<Integer, PartitionRestore> partitions) {}
}
