/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import static java.util.Objects.requireNonNull;

import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.storage.RaftStorage;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.log.BackupLogException;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.management.BackupMetadataSyncer;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryView;
import io.camunda.zeebe.backup.segment.HistoryLineage;
import io.camunda.zeebe.backup.segment.HistoryLineage.Stretch;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.Journal;
import io.camunda.zeebe.journal.JournalMetaStore.InMemory;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.journal.file.SegmentedJournal;
import io.camunda.zeebe.log.format.RaftEntryReader;
import io.camunda.zeebe.log.format.RawLogRecord;
import io.camunda.zeebe.protocol.record.MessageHeaderDecoder;
import io.camunda.zeebe.protocol.record.RecordMetadataDecoder;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.SnapshotFileInfoProvider;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotId;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.SortedSet;
import java.util.UUID;
import java.util.function.Consumer;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Restores a backup from the given {@link io.camunda.zeebe.backup.api.BackupStore}. */
public class PartitionRestoreService {
  private static final Logger LOG = LoggerFactory.getLogger(PartitionRestoreService.class);
  final BackupStore backupStore;
  final int partitionId;

  final Path rootDirectory;
  private final RaftPartition partition;
  private final int brokerId;
  private final SnapshotFileInfoProvider fileInfoProvider;
  private final MeterRegistry meterRegistry;
  private final RaftMembersSource raftMembersSource;
  private @Nullable StreamingBackupReader streamingBackupReader;

  public PartitionRestoreService(
      final BackupStore backupStore,
      final RaftPartition partition,
      final int brokerId,
      final SnapshotFileInfoProvider fileInfoProvider,
      final MeterRegistry meterRegistry,
      final RaftMembersSource raftMembersSource) {
    this.backupStore = backupStore;
    partitionId = partition.id().number();
    rootDirectory = partition.dataDirectory().toPath();
    this.partition = partition;
    this.brokerId = brokerId;
    this.fileInfoProvider = requireNonNull(fileInfoProvider);
    this.meterRegistry = meterRegistry;
    this.raftMembersSource = requireNonNull(raftMembersSource);
  }

  /**
   * Downloads a single backup and restores it to the partition's data directory. The backup is
   * truncated to the checkpoint position.
   */
  public void restore(final long backupId, final BackupValidator validator)
      throws IOException, FlushException {
    restore(PartitionRestore.ofBackups(backupId), validator);
  }

  /**
   * Downloads backups, restores them to the partition's data directory. Backups are truncated to
   * checkpoint positions, and the last one to the restore's checkpoint position when it has one.
   *
   * <p>Each backup is read in its own layout: a streaming backup, whose descriptor names a history,
   * from the store's {@link ObjectStore}, and any other backup from its own snapshot and journal
   * files. The snapshot is installed once, from the first backup, and the log of every backup is
   * appended to one journal, which must continue exactly where the previous backup ended.
   * Consecutive streaming backups of one history are read in one pass, which checks that every
   * backup's checkpoint record ends an entry and is directly followed by the next backup's records.
   *
   * @param restore what the partition is restored from
   */
  public void restore(final PartitionRestore restore, final BackupValidator validator)
      throws IOException, FlushException {
    validateBackupIds(restore.backupIds());
    // Ensure stale local upload progress never survives an in-place or reused-directory restore.
    FileUploadProgress.deleteFiles(rootDirectory);

    try (final var restoredJournal =
        SegmentedJournal.builder(partition.getMeterRegistry())
            .withDirectory(rootDirectory.toFile())
            .withName(partition.name())
            .withMetaStore(new InMemory())
            .build()) {
      Backup previousBackup = null;
      LogId streamedLogId = null;
      StreamedRun run = null;
      StreamedRun lastStreamedRun = null;
      long snapshotIndex = 0;
      Optional<FirstPositionBound> firstPositionBound = Optional.empty();
      long untilPosition = -1;
      final long lastBackupId = restore.backupIds().last();
      for (final var backupId : restore.backupIds()) {
        final var restoreTarget =
            rootDirectory.resolve("restoring-partition" + partitionId + "-backup-" + backupId);
        FileUtil.ensureDirectoryExists(restoreTarget);
        final var backup = download(backupId, restoreTarget, validator);
        final var checkpointPosition = backup.descriptor().checkpointPosition();
        untilPosition =
            backupId == lastBackupId
                ? restore.checkpointPosition().orElse(checkpointPosition)
                : checkpointPosition;
        final var historyId = backup.descriptor().historyId();
        if (historyId.isPresent()) {
          streamedLogId = streamedLogId(backup, streamedLogId);
          if (run != null && run.historyId().equals(historyId.get())) {
            run.extend(backup, untilPosition);
          } else {
            if (run != null) {
              appendStreamedLog(run, restoredJournal);
              lastStreamedRun = run;
            }
            if (previousBackup == null) {
              // Only the first snapshot is needed, the log covers everything after it.
              final var snapshot = installArchivedSnapshot(backup, streamedLogId, restoreTarget);
              snapshotIndex = snapshot.index();
              final var streamFrom =
                  FirstPositionBound.earliest(
                      backup.descriptor().firstLogPosition().stream()
                          .mapToObj(FirstPositionBound::firstLogPosition)
                          .findFirst(),
                      snapshot.exportBound());
              restoredJournal.reset(streamStart(backup, streamedLogId, snapshotIndex, streamFrom));
              firstPositionBound = FirstPositionBound.earliest(streamFrom, snapshot.replayBound());
            } else {
              requireLineageHoldsRestoredJournal(
                  lastStreamedRun, backup, streamedLogId, restoredJournal);
            }
            run =
                new StreamedRun(
                    streamedLogId, historyId.get(), previousBackup, backup, untilPosition);
          }
        } else {
          if (run != null) {
            appendStreamedLog(run, restoredJournal);
            lastStreamedRun = run;
            run = null;
          }
          if (previousBackup == null) {
            snapshotIndex = moveSnapshotFiles(backup);
          }
          renameLegacyJournalFiles(restoreTarget);
          // Records the backup's files hold past its checkpoint are not proven to be the log that
          // continued it, so a marker after it is restored from the log uploaded after it.
          copyBetweenCheckpoints(
              previousBackup,
              Math.min(untilPosition, checkpointPosition),
              restoreTarget,
              restoredJournal);
          if (untilPosition > checkpointPosition) {
            requireEndsAtCheckpoint(restoredJournal, backup);
            // only the last backup reaches past its checkpoint, so the run is read after the loop
            final var uploaded = uploadedLogAfter(backup, untilPosition);
            run =
                new StreamedRun(
                    uploaded.logId(), uploaded.historyId(), backup, backup, untilPosition);
          }
        }
        previousBackup = backup;
        FileUtil.deleteFolder(restoreTarget);
      }
      final boolean endsStreamed = run != null;
      // restoring past the last backup's checkpoint ends at a marker taken after it
      final boolean endsAtMarker =
          untilPosition > requireNonNull(previousBackup).descriptor().checkpointPosition();
      if (run != null) {
        appendStreamedLog(run, restoredJournal);
      }
      restoredJournal.flush();
      final var lastRestoredRecord =
          verifyRestoredJournal(
              restoredJournal,
              restore.backupIds().first(),
              snapshotIndex,
              firstPositionBound,
              untilPosition,
              endsStreamed,
              endsAtMarker);
      // The record data is valid only while the journal is open
      if (raftMembersSource == RaftMembersSource.TARGET_TOPOLOGY) {
        storeRestoredConfiguration(lastRestoredRecord);
      }
    }
  }

  /**
   * Where the journal restored from the first, streaming backup starts: right after the snapshot,
   * or earlier if {@code streamFrom}, the backup's first log position or the position exporters
   * resume after the snapshot from, lies before the snapshot, as records a lagging exporter has not
   * exported yet must survive the restore. Rewinding toward the exporters' position even if the
   * backup advertises a later first log position keeps the restored partition able to start
   * exporting. A missing entry between that position and the snapshot fails the restore rather than
   * dropping records an exporter still needs.
   */
  private long streamStart(
      final Backup backup,
      final LogId logId,
      final long snapshotIndex,
      final Optional<FirstPositionBound> streamFrom) {
    if (snapshotIndex == 0 || streamFrom.isEmpty()) {
      return snapshotIndex + 1;
    }
    final var bound = streamFrom.get();
    try {
      return streamingBackupReader(backup)
          .logView()
          .streamStartTowardPosition(
              logId,
              backup.descriptor().historyId().orElseThrow(),
              bound.position(),
              snapshotIndex + 1);
    } catch (final BackupLogException e) {
      throw new IllegalStateException(
          "Failed to find the log of backup %s from position %d, %s: %s"
              .formatted(backup.id(), bound.position(), bound.requiredBy(), e.getMessage()),
          e);
    }
  }

  /**
   * Rejects a streaming backup whose history does not hold the entries restored so far. Through the
   * last entry streamed from an earlier run of streaming backups, both lineages must agree; the
   * entries restored after that from legacy backups are checked against the backup's history by
   * {@link #requireLegacyEntriesOnLineage}.
   */
  private void requireLineageHoldsRestoredJournal(
      final @Nullable StreamedRun lastStreamedRun,
      final Backup backup,
      final LogId logId,
      final Journal restoredJournal) {
    long streamedThroughIndex = 0;
    if (lastStreamedRun != null) {
      streamedThroughIndex = lastStreamedRun.restoredThroughIndex();
      requireSameLineage(lastStreamedRun, backup, streamedThroughIndex);
    }
    if (restoredJournal.getLastIndex() > streamedThroughIndex) {
      requireLegacyEntriesOnLineage(backup, logId, restoredJournal, streamedThroughIndex);
    }
  }

  /**
   * Requires the entries restored from legacy backups after {@code streamedThroughIndex} to equal
   * the entries the backup's history holds at the same indices, from the first fork of its lineage
   * among them on. Without this, a history forked at index 2 could continue a legacy journal ending
   * at index 4 although it replaced entries 3 and 4. Without such a fork, the legacy entries are
   * only checked by the position the streamed log continues at. If the legacy journal starts after
   * the entry following the fork, the legacy snapshot already holds the state of the entries in
   * between, which cannot be compared, so the backup is rejected.
   */
  private void requireLegacyEntriesOnLineage(
      final Backup backup,
      final LogId logId,
      final Journal restoredJournal,
      final long streamedThroughIndex) {
    final long lastIndex = restoredJournal.getLastIndex();
    final UUID historyId = backup.descriptor().historyId().orElseThrow();
    final var logView = streamingBackupReader(backup).logView();
    final var forkIndex =
        logView.resolveLineage(logId, historyId, lastIndex).stretches().stream()
            .skip(1)
            .mapToLong(Stretch::afterIndex)
            .filter(index -> index >= streamedThroughIndex && index < lastIndex)
            .min();
    if (forkIndex.isEmpty()) {
      return;
    }
    final long fromIndex = forkIndex.getAsLong() + 1;
    final long legacyFirstIndex = restoredJournal.getFirstIndex();
    if (fromIndex < legacyFirstIndex) {
      throw new IllegalStateException(
          "Expected backup %s of history %s to continue the journal restored from legacy backups, but its lineage forks at index %d and the restored journal starts at index %d after the snapshot, so the entries [%d, %d] the snapshot holds the state of cannot be checked against the fork"
              .formatted(
                  backup.id(),
                  historyId,
                  forkIndex.getAsLong(),
                  legacyFirstIndex,
                  fromIndex,
                  legacyFirstIndex - 1));
    }
    try (final var reader = restoredJournal.openReader()) {
      reader.seek(fromIndex);
      logView.streamIndexRange(
          logId,
          historyId,
          fromIndex,
          lastIndex,
          entry -> {
            final var restored = reader.next();
            if (restored.asqn() != entry.asqn() || restored.data().compareTo(entry.data()) != 0) {
              throw new IllegalStateException(
                  "Expected backup %s of history %s to continue the journal restored from legacy backups, but its lineage forks at index %d and its entry %d differs from the restored one"
                      .formatted(backup.id(), historyId, forkIndex.getAsLong(), entry.index()));
            }
          });
    } catch (final BackupLogException e) {
      throw new IllegalStateException(
          "Expected backup %s of history %s to hold the entries [%d, %d] restored from legacy backups, as its lineage forks at index %d, but they cannot be read: %s"
              .formatted(
                  backup.id(),
                  historyId,
                  fromIndex,
                  lastIndex,
                  forkIndex.getAsLong(),
                  e.getMessage()),
          e);
    }
  }

  /**
   * Rejects a streaming backup of another history than the journal restored so far was streamed
   * from, unless both histories hold the same entries up to {@code restoredLastIndex}, the last
   * index streamed from it: the new history must fork at or after that index, so it does not
   * replace entries already restored.
   */
  private void requireSameLineage(
      final StreamedRun previous, final Backup backup, final long restoredLastIndex) {
    final var logView = streamingBackupReader(backup).logView();
    final UUID historyId = backup.descriptor().historyId().orElseThrow();
    final var restoredLineage =
        nonEmptyStretches(
            logView.resolveLineage(previous.logId(), previous.historyId(), restoredLastIndex));
    final var backupLineage =
        nonEmptyStretches(logView.resolveLineage(previous.logId(), historyId, restoredLastIndex));
    if (!restoredLineage.equals(backupLineage)) {
      throw new IllegalStateException(
          "Expected backup %s of history %s to continue the journal restored through index %d from history %s, but its lineage %s replaces entries of the restored lineage %s"
              .formatted(
                  backup.id(),
                  historyId,
                  restoredLastIndex,
                  previous.historyId(),
                  backupLineage,
                  restoredLineage));
    }
  }

  private static List<Stretch> nonEmptyStretches(final HistoryLineage lineage) {
    return lineage.stretches().stream()
        .filter(stretch -> stretch.afterIndex() < stretch.throughIndex())
        .toList();
  }

  /**
   * Verifies that the restored journal continues the installed snapshot without a gap, starting at
   * index 1 if no snapshot was installed, has its first record at or before {@code
   * firstPositionBound} if the first backup is a streaming backup, and ends with an entry whose
   * last record is at the restore position. A journal ending with a legacy backup's log only has
   * its last entry's first record position checked, the way that log was copied. A journal restored
   * up to a marker after the last backup must end with that marker's checkpoint record.
   */
  private static JournalRecord verifyRestoredJournal(
      final Journal restoredJournal,
      final long firstBackupId,
      final long snapshotIndex,
      final Optional<FirstPositionBound> firstPositionBound,
      final long expectedLastPosition,
      final boolean endsStreamed,
      final boolean endsAtMarker) {
    if (restoredJournal.isEmpty()) {
      throw new IllegalStateException(
          "Expected the journal restored from backup %d to end at position %d, but it is empty"
              .formatted(firstBackupId, expectedLastPosition));
    }
    if (restoredJournal.getFirstIndex() > snapshotIndex + 1) {
      throw new IllegalStateException(
          "Expected the journal restored from backup %d to start at or before index %d to continue snapshot index %d, but it starts at index %d"
              .formatted(
                  firstBackupId,
                  snapshotIndex + 1,
                  snapshotIndex,
                  restoredJournal.getFirstIndex()));
    }
    final var entryReader = new RaftEntryReader();
    try (final var reader = restoredJournal.openReader()) {
      if (firstPositionBound.isPresent()) {
        final var bound = firstPositionBound.get();
        final long firstPosition = firstRecordPosition(reader);
        if (firstPosition < 0 || firstPosition > bound.position()) {
          throw new IllegalStateException(
              "Expected the journal restored from backup %d to hold a record at or before position %d, %s, but its first record is at position %d"
                  .formatted(firstBackupId, bound.position(), bound.requiredBy(), firstPosition));
        }
      }
      reader.seekToLast();
      final var lastEntry = reader.next();
      final long lastPosition =
          endsStreamed ? lastRecordPosition(entryReader, lastEntry.data()) : lastEntry.asqn();
      if (lastPosition != expectedLastPosition) {
        throw new IllegalStateException(
            "Expected the journal restored from backup %d to end with the record at position %d, but its last entry %d holds positions %d to %d"
                .formatted(
                    firstBackupId,
                    expectedLastPosition,
                    lastEntry.index(),
                    lastEntry.asqn(),
                    lastPosition));
      }
      if (endsAtMarker) {
        requireCheckpointRecord(entryReader, lastEntry.data(), expectedLastPosition);
      }
      return lastEntry;
    }
  }

  /**
   * Requires the record at {@code markerPosition}, with which the restored journal ends, to be a
   * checkpoint record: a marker's position is that of the checkpoint record that created it, so any
   * other record means the restore ended somewhere else than at the marker.
   */
  private static void requireCheckpointRecord(
      final RaftEntryReader entryReader, final DirectBuffer entryData, final long markerPosition) {
    ValueType valueType = ValueType.NULL_VAL;
    final var records = entryReader.readRecords(entryData);
    for (RawLogRecord record; (record = records.next()) != null; ) {
      if (record.position() == markerPosition) {
        valueType = valueType(record);
      }
    }
    if (valueType != ValueType.CHECKPOINT) {
      throw new IllegalStateException(
          "Expected the restored record at position %d to be the checkpoint record of the marker restored to, but it is a %s record"
              .formatted(markerPosition, valueType));
    }
  }

  private static ValueType valueType(final RawLogRecord record) {
    if (record.metadataLength() < MessageHeaderDecoder.ENCODED_LENGTH) {
      return ValueType.NULL_VAL;
    }
    final var header =
        new MessageHeaderDecoder().wrap(record.metadataBuffer(), record.metadataOffset());
    return new RecordMetadataDecoder()
        .wrap(
            record.metadataBuffer(),
            record.metadataOffset() + header.encodedLength(),
            header.blockLength(),
            header.version())
        .valueType();
  }

  /**
   * Requires the journal copied from a legacy backup to end with the backup's checkpoint record, so
   * that the log uploaded after the backup continues it. The copy ends with the entry the
   * checkpoint record starts, so a checkpoint record batched with later records leaves them in the
   * journal, which the uploaded log would then hold again.
   */
  private static void requireEndsAtCheckpoint(final Journal restoredJournal, final Backup backup) {
    final long checkpointPosition = backup.descriptor().checkpointPosition();
    if (restoredJournal.isEmpty()) {
      throw new IllegalStateException(
          "Expected the journal restored from legacy backup %d to end with its checkpoint record at position %d, but it is empty"
              .formatted(backup.id().checkpointId(), checkpointPosition));
    }
    try (final var reader = restoredJournal.openReader()) {
      reader.seekToLast();
      final var lastEntry = reader.next();
      final long lastPosition = lastRecordPosition(new RaftEntryReader(), lastEntry.data());
      if (lastPosition != checkpointPosition) {
        throw new IllegalStateException(
            "Expected the journal restored from legacy backup %d to end with its checkpoint record at position %d to continue with the log uploaded after it, but its last entry %d holds positions %d to %d"
                .formatted(
                    backup.id().checkpointId(),
                    checkpointPosition,
                    lastEntry.index(),
                    lastEntry.asqn(),
                    lastPosition));
      }
    }
  }

  /** The position of the first record in the journal, or {@code -1} if it holds none. */
  private static long firstRecordPosition(final JournalReader reader) {
    reader.seekToFirst();
    while (reader.hasNext()) {
      final long asqn = reader.next().asqn();
      if (asqn != SegmentedJournal.ASQN_IGNORE) {
        return asqn;
      }
    }
    return -1;
  }

  /** The position of the last record in a Raft entry, or {@code -1} if it holds none. */
  private static long lastRecordPosition(
      final RaftEntryReader entryReader, final DirectBuffer data) {
    long last = -1;
    final var records = entryReader.readRecords(data);
    for (RawLogRecord record; (record = records.next()) != null; ) {
      last = record.position();
    }
    return last;
  }

  /**
   * The restored log holds the members of the backed up cluster. These can differ from the members
   * that hold the restored data. Then a partition can lose its leader.
   *
   * <p>Store the members also when the log has no configuration entry. Replicas can restore
   * different backup copies, and only some copies can hold such an entry.
   */
  private void storeRestoredConfiguration(final JournalRecord lastRestoredRecord) {
    final var members = partition.members();
    LOG.info(
        "The restore stores the members {} as the Raft configuration of partition {}. Raft then ignores the configuration entries in the restored log.",
        members,
        partitionId);
    RaftStorage.builder(meterRegistry)
        .withPrefix(partition.name())
        .withPartitionId(partitionId)
        .withDirectory(rootDirectory.toFile())
        .build()
        .storeConfigurationAt(lastRestoredRecord, members);
  }

  private static void validateBackupIds(final SortedSet<Long> backupIds) {
    if (backupIds.isEmpty()) {
      throw new IllegalArgumentException("No backups to restore");
    }
    if (backupIds.first() < 0) {
      throw new IllegalArgumentException(
          "Backup id must not be negative but was " + backupIds.first());
    }
  }

  /**
   * This copies records from the journal in the source directory to the target journal. Records
   * outside of the range <code>(previousBackup.checkpointPosition, untilPosition]</code> are
   * skipped.
   *
   * <p>If this is the first backup we are restoring, the target journal will be reset to match the
   * index of the source journal.
   */
  private void copyBetweenCheckpoints(
      final @Nullable Backup previousBackup,
      final long untilPosition,
      final Path sourceDirectory,
      final Journal targetJournal) {
    try (final var sourceJournal =
            SegmentedJournal.builder(partition.getMeterRegistry())
                .withDirectory(sourceDirectory.toFile())
                .withName(partition.name())
                .withMetaStore(new InMemory())
                .build();
        final var sourceReader = sourceJournal.openReader()) {
      if (previousBackup != null) {
        skipOverCheckpoint(
            sourceReader,
            previousBackup.descriptor().checkpointPosition(),
            targetJournal.getLastIndex() + 1);
      }

      if (previousBackup == null) {
        LOG.debug(
            "Resetting target journal to index {} to match source journal",
            sourceReader.getNextIndex());
        targetJournal.reset(sourceReader.getNextIndex());
      }

      copyUntilCheckpoint(targetJournal, sourceReader, untilPosition);
    }
  }

  /**
   * Positions {@code reader} after the previous backup's checkpoint record, with which the restored
   * journal ends, so that the next source entry is at {@code expectedNextIndex}.
   *
   * <p>The log of a backup does not hold the previous checkpoint record if that record was the last
   * entry of a segment compacted before the backup was taken. Such a log continues the restored
   * journal only if it starts exactly at {@code expectedNextIndex} and its first record, after any
   * leading entries without records, is at the position right after the checkpoint; it is then
   * copied from its first entry.
   */
  private static void skipOverCheckpoint(
      final JournalReader reader, final long checkpointPosition, final long expectedNextIndex) {
    reader.seekToAsqn(checkpointPosition);
    if (reader.hasNext()) {
      final var record = reader.next();
      if (record.asqn() == checkpointPosition) {
        requireJoinAtIndex(record.index() + 1, expectedNextIndex, checkpointPosition);
        LOG.debug("Skipped over checkpoint record {} from source journal", record);
        return;
      }
    }

    reader.seekToFirst();
    if (!reader.hasNext()) {
      throw failedToFindCheckpointRecord(checkpointPosition, reader);
    }
    final long firstIndex = reader.getNextIndex();
    var record = reader.next();
    while (record.asqn() == SegmentedJournal.ASQN_IGNORE && reader.hasNext()) {
      record = reader.next();
    }
    if (record.asqn() != checkpointPosition + 1) {
      throw failedToFindCheckpointRecord(checkpointPosition, reader);
    }
    requireJoinAtIndex(firstIndex, expectedNextIndex, checkpointPosition);
    reader.seekToFirst();
    LOG.debug(
        "Source journal starts at index {} right after checkpoint position {}",
        firstIndex,
        checkpointPosition);
  }

  private static void requireJoinAtIndex(
      final long nextSourceIndex, final long expectedNextIndex, final long checkpointPosition) {
    if (nextSourceIndex != expectedNextIndex) {
      throw new IllegalStateException(
          "Failed to restore from backup. Expected the log after checkpoint position %d to continue at index %d, but it continues at index %d."
              .formatted(checkpointPosition, expectedNextIndex, nextSourceIndex));
    }
  }

  private static void copyUntilCheckpoint(
      final Journal targetJournal,
      final JournalReader sourceReader,
      final long checkpointPosition) {
    while (sourceReader.hasNext()) {
      final var record = sourceReader.next();
      targetJournal.append(record.asqn(), new DirectBufferWriter(record.data()));
      if (record.asqn() == checkpointPosition) {
        LOG.debug("Copied up to checkpoint record {} from source journal", record);
        return;
      }
    }
    throw failedToFindCheckpointRecord(checkpointPosition, sourceReader);
  }

  private static IllegalStateException failedToFindCheckpointRecord(
      final long checkpointPosition, final JournalReader reader) {
    reader.seekToFirst();
    final var firstEntry = reader.hasNext() ? reader.next() : null;
    reader.seekToLast();
    final var lastEntry = reader.hasNext() ? reader.next() : null;
    LOG.error(
        "Cannot find the checkpoint record at position {}. Log contains first record: (index = {}, position= {}) last record: (index = {}, position= {}). Restoring from this state can lead to inconsistent state. Aborting restore.",
        checkpointPosition,
        firstEntry != null ? firstEntry.index() : -1,
        firstEntry != null ? firstEntry.asqn() : -1,
        lastEntry != null ? lastEntry.index() : -1,
        lastEntry != null ? lastEntry.asqn() : -1);
    return new IllegalStateException(
        "Failed to restore from backup. Cannot find a record at checkpoint position %d in the log."
            .formatted(checkpointPosition));
  }

  /**
   * Renames any journal segment files in the restore target that use the legacy partition group
   * name {@code raft-partition} to the current partition name. This allows restoring backups taken
   * with the old partition group naming (see #50538) by a broker using the new {@code default}
   * naming.
   *
   * <p>The source {@link SegmentedJournal} used by {@link #copyBetweenCheckpoints} discovers
   * segments by exact prefix match against {@link RaftPartition#name()}; without this rename, files
   * from old backups are invisible to it and the restore fails with a missing checkpoint.
   */
  private void renameLegacyJournalFiles(final Path restoreTarget) throws IOException {
    final var legacyPrefix = "raft-partition-partition-" + partitionId;
    final var currentPrefix = partition.name();
    if (legacyPrefix.equals(currentPrefix)) {
      return;
    }
    try (final var files = Files.newDirectoryStream(restoreTarget)) {
      for (final var file : files) {
        final var fileName = file.getFileName().toString();
        if (fileName.startsWith(legacyPrefix + "-") && fileName.endsWith(".log")) {
          final var newName = currentPrefix + fileName.substring(legacyPrefix.length());
          LOG.debug("Renaming legacy journal file {} to {}", fileName, newName);
          Files.move(file, restoreTarget.resolve(newName), StandardCopyOption.ATOMIC_MOVE);
        }
      }
    }
  }

  /** Installs the snapshot of a backup in the legacy layout and returns its index, or 0 if none. */
  private long moveSnapshotFiles(final Backup backup) {
    final var snapshotId = backup.descriptor().snapshotId();
    if (snapshotId.isEmpty()) {
      return 0;
    }
    return installSnapshot(snapshotId.get(), backup.snapshot().namedFiles()).getIndex();
  }

  /**
   * Installs the archived snapshot named by a streaming backup and returns it, or {@link
   * InstalledSnapshot#NONE} if the backup has none. The archive's manifest must describe the named
   * snapshot, which must lie on the backup's history before its checkpoint, so that the journal is
   * reset to the index of the snapshot actually installed.
   */
  private InstalledSnapshot installArchivedSnapshot(
      final Backup backup, final LogId logId, final Path restoreTarget) {
    final var descriptor = backup.descriptor();
    if (descriptor.snapshotId().isEmpty()) {
      return InstalledSnapshot.NONE;
    }
    final String snapshotId = descriptor.snapshotId().get();
    final long snapshotIndex = snapshotIndex(snapshotId);
    final var reader = streamingBackupReader(backup);
    final var downloaded =
        reader.snapshotArchive().download(logId, snapshotId, restoreTarget.resolve("snapshot"));
    final var manifest = downloaded.manifest();
    if (!manifest.snapshotId().equals(snapshotId) || manifest.index() != snapshotIndex) {
      throw new IllegalStateException(
          "Expected the archived snapshot of backup %s to be %s at index %d, but its manifest describes %s at index %d"
              .formatted(
                  backup.id(), snapshotId, snapshotIndex, manifest.snapshotId(), manifest.index()));
    }
    final UUID historyId = descriptor.historyId().orElseThrow();
    if (!reader
        .logView()
        .isEligibleSnapshot(logId, historyId, manifest, descriptor.checkpointPosition())) {
      throw new IllegalStateException(
          "Expected the archived snapshot %s of backup %s to precede checkpoint position %d on history %s, but it does not: %s"
              .formatted(
                  snapshotId, backup.id(), descriptor.checkpointPosition(), historyId, manifest));
    }
    final var metadata = installSnapshot(snapshotId, downloaded.files()).getMetadata();
    if (manifest.processedPosition() != metadata.processedPosition()
        || manifest.lastFollowupEventPosition() != metadata.lastFollowupEventPosition()
        || manifest.minExportedPosition() != metadata.minExportedPosition()
        || manifest.maxExportedPosition() != metadata.maxExportedPosition()) {
      throw new IllegalStateException(
          "Expected the archived snapshot %s of backup %s to have the positions its manifest names, but the snapshot has processed position %d, last follow-up event position %d, and exported positions %d to %d: %s"
              .formatted(
                  snapshotId,
                  backup.id(),
                  metadata.processedPosition(),
                  metadata.lastFollowupEventPosition(),
                  metadata.minExportedPosition(),
                  metadata.maxExportedPosition(),
                  manifest));
    }
    if (metadata.minExportedPosition() == 0) {
      // exporter bootability for snapshots without a known lower bound is tracked in #73399
      LOG.warn(
          "The archived snapshot {} of backup {} reports a lowest exported position of 0, so its exporters' lower bound is unknown; the restore cannot verify that the restored journal holds the records its exporters resume from",
          snapshotId,
          backup.id());
    }
    return new InstalledSnapshot(
        snapshotIndex, metadata.processedPosition(), metadata.minExportedPosition());
  }

  /** Installs and verifies the snapshot, and returns it as installed. */
  private PersistedSnapshot installSnapshot(
      final String snapshotId, final Map<String, Path> files) {
    @SuppressWarnings("resource")
    final FileBasedSnapshotStore snapshotStore =
        new FileBasedSnapshotStore(
            brokerId,
            partition.id(),
            partition.dataDirectory().toPath(),
            fileInfoProvider,
            meterRegistry);

    try {
      snapshotStore.restore(snapshotId, files);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return snapshotStore
        .getLatestSnapshot()
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "Expected snapshot %s to be installed".formatted(snapshotId)));
  }

  private static long snapshotIndex(final String snapshotId) {
    return FileBasedSnapshotId.ofFileName(snapshotId).getOrThrow().getIndex();
  }

  /**
   * Appends the log of a run of streaming backups of one history to the restored journal, from the
   * entry after its last one up to the run's last position, in one pass. After a previous backup,
   * whose checkpoint record the journal ends with, the first streamed record must be at the
   * position right after that checkpoint.
   */
  private void appendStreamedLog(final StreamedRun run, final Journal restoredJournal) {
    final long fromIndex = restoredJournal.getLastIndex() + 1;
    final var previousBackup = run.previousBackup();
    final long expectedFirstPosition =
        previousBackup == null ? -1 : previousBackup.descriptor().checkpointPosition() + 1;
    final var appender =
        new StreamedEntryAppender(restoredJournal, expectedFirstPosition, run.checkpoints());
    try {
      streamingBackupReader(run.lastBackup())
          .logView()
          .streamUntilPosition(
              run.logId(), run.historyId(), fromIndex, run.untilPosition(), appender);
    } catch (final BackupLogException e) {
      throw new IllegalStateException(
          "Failed to restore the log of %s from index %d up to position %d: %s"
              .formatted(run.describeBackups(), fromIndex, run.untilPosition(), e.getMessage()),
          e);
    }
    appender.requireCheckpointsPassed();
    run.restoredThrough(restoredJournal.getLastIndex());
  }

  /**
   * The log uploaded after the given legacy backup, from which a restore continues past its
   * checkpoint up to {@code untilPosition}. A legacy backup does not name the log, so it is
   * resolved from the partition's backup metadata, like the restore validation does to find how far
   * it reaches.
   */
  private TailLogSource uploadedLogAfter(final Backup backup, final long untilPosition) {
    final var metadata =
        backupStore
            .loadBackupMetadata(partitionId)
            .join()
            .map(this::parseBackupMetadata)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "Expected the backup metadata of partition %d to name the log uploaded after backup %s up to position %d, but there is none"
                            .formatted(partitionId, backup.id(), untilPosition)));
    final var source =
        TailLogSource.resolve(
                partitionId, backup.id().checkpointId(), metadata, backup.descriptor())
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "Expected the backup metadata of partition %d to name the cluster and tenant of the log uploaded after backup %s up to position %d, but it names none that agree with the backup"
                            .formatted(partitionId, backup.id(), untilPosition)));
    LOG.info(
        "Restoring partition {} past legacy backup {} up to position {} from the log uploaded under cluster '{}', tenant '{}', and history {}",
        partitionId,
        backup.id().checkpointId(),
        untilPosition,
        source.logId().clusterId(),
        source.logId().tenantId(),
        source.historyId());
    return source;
  }

  private BackupMetadata parseBackupMetadata(final byte[] content) {
    try {
      return BackupMetadataSyncer.MAPPER.readValue(content, BackupMetadata.class);
    } catch (final IOException e) {
      throw new UncheckedIOException(
          "Failed to parse the backup metadata of partition " + partitionId, e);
    }
  }

  /**
   * The log the streaming backups of this partition are read from. Every streaming backup restored
   * together must name the same cluster and tenant, so they are read from one log.
   */
  private LogId streamedLogId(final Backup backup, final @Nullable LogId previousLogId) {
    final var descriptor = backup.descriptor();
    final var clusterId =
        descriptor.clusterId().orElseThrow(() -> missingSourceIdentity(backup, "cluster ID"));
    final var tenantId =
        descriptor.tenantId().orElseThrow(() -> missingSourceIdentity(backup, "tenant ID"));
    final var logId = new LogId(clusterId, tenantId, partitionId);
    if (previousLogId != null && !previousLogId.equals(logId)) {
      throw new IllegalStateException(
          "Expected the backups restored together to come from one log, but backup %s comes from cluster '%s' and tenant '%s' after a backup from cluster '%s' and tenant '%s'"
              .formatted(
                  backup.id(),
                  clusterId,
                  tenantId,
                  previousLogId.clusterId(),
                  previousLogId.tenantId()));
    }
    return logId;
  }

  private static IllegalStateException missingSourceIdentity(
      final Backup backup, final String field) {
    return new IllegalStateException(
        "Expected streaming backup %s to name its source %s, but it has none"
            .formatted(backup.id(), field));
  }

  private StreamingBackupReader streamingBackupReader(final Backup backup) {
    if (streamingBackupReader == null) {
      final ObjectStore objectStore;
      try {
        objectStore = backupStore.objectStore();
      } catch (final UnsupportedOperationException e) {
        throw new IllegalStateException(
            "Cannot restore streaming backup %s because the backup store does not expose an object store"
                .formatted(backup.id()),
            e);
      }
      streamingBackupReader =
          new StreamingBackupReader(
              new BackupLogView(objectStore), new SnapshotArchive(objectStore));
    }
    return streamingBackupReader;
  }

  private Backup download(
      final long checkpointId, final Path tempRestoringDirectory, final BackupValidator validator) {
    final var validBackup = findValidBackup(checkpointId, validator);
    LOG.atInfo().addKeyValue("backup", validBackup).setMessage("Restoring backup").log();
    return backupStore.restore(validBackup, tempRestoringDirectory).join();
  }

  private BackupIdentifier findValidBackup(
      final long checkpointId, final BackupValidator validator) {
    final var searchPattern =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.of(partitionId), CheckpointPattern.of(checkpointId));
    LOG.atInfo()
        .addKeyValue("pattern", searchPattern)
        .setMessage("Searching for completed backup")
        .log();
    final var statuses = backupStore.list(searchPattern).join();
    final var validStatus =
        statuses.stream()
            .filter(status -> status.statusCode() == BackupStatusCode.COMPLETED)
            .findAny()
            .orElseThrow(
                () ->
                    new NoSuchElementException(
                        "Could not find a completed backup with id %d.".formatted(checkpointId)));
    validator.validateStatus(validStatus);
    return validStatus.id();
  }

  /** Reads streaming backups from the backup store's object store. */
  private record StreamingBackupReader(BackupLogView logView, SnapshotArchive snapshotArchive) {}

  /**
   * The archived snapshot installed from the first, streaming backup, with the positions the
   * restored journal must hold records from for the partition to start on it.
   */
  private record InstalledSnapshot(long index, long processedPosition, long minExportedPosition) {
    private static final InstalledSnapshot NONE = new InstalledSnapshot(0, 0, 0);

    /**
     * The stream processor replays the journal from the record after the processed position, so a
     * journal starting after it misses records; none if the snapshot processed no record.
     */
    private Optional<FirstPositionBound> replayBound() {
      return processedPosition > 0
          ? Optional.of(
              new FirstPositionBound(
                  processedPosition + 1,
                  "the position after the snapshot's processed position %d"
                      .formatted(processedPosition)))
          : Optional.empty();
    }

    /**
     * Exporters resume from the record after their lowest exported position, and the partition
     * fails to start if the journal starts after it. None if the snapshot has no exporters ({@link
     * Long#MAX_VALUE}) or was taken before their position was known ({@code 0}).
     */
    private Optional<FirstPositionBound> exportBound() {
      return minExportedPosition > 0 && minExportedPosition < Long.MAX_VALUE
          ? Optional.of(
              new FirstPositionBound(
                  minExportedPosition + 1,
                  "the position after the snapshot's lowest exported position %d"
                      .formatted(minExportedPosition)))
          : Optional.empty();
    }
  }

  /**
   * A position the journal restored from the first, streaming backup must hold a record at or
   * before; {@code requiredBy} names what requires it.
   */
  private record FirstPositionBound(long position, String requiredBy) {

    private static FirstPositionBound firstLogPosition(final long position) {
      return new FirstPositionBound(position, "its first log position");
    }

    private static Optional<FirstPositionBound> earliest(
        final Optional<FirstPositionBound> first, final Optional<FirstPositionBound> second) {
      if (first.isEmpty()) {
        return second;
      }
      if (second.isEmpty()) {
        return first;
      }
      return first.get().position() <= second.get().position() ? first : second;
    }
  }

  /**
   * Consecutive streaming backups of one history, read from the restored journal's end up to the
   * last backup's position in one pass. Used once and discarded.
   */
  private static final class StreamedRun {
    private final LogId logId;
    private final UUID historyId;
    private final @Nullable Backup previousBackup;
    private final Backup firstBackup;
    private final List<Long> checkpoints = new ArrayList<>();
    private Backup lastBackup;
    private long untilPosition;
    private long restoredThroughIndex = -1;

    private StreamedRun(
        final LogId logId,
        final UUID historyId,
        final @Nullable Backup previousBackup,
        final Backup firstBackup,
        final long untilPosition) {
      this.logId = logId;
      this.historyId = historyId;
      this.previousBackup = previousBackup;
      this.firstBackup = firstBackup;
      lastBackup = firstBackup;
      this.untilPosition = untilPosition;
    }

    /** Extends the run by {@code backup}, after the checkpoint of the run's last backup. */
    private void extend(final Backup backup, final long untilPosition) {
      checkpoints.add(this.untilPosition);
      lastBackup = backup;
      this.untilPosition = untilPosition;
    }

    private LogId logId() {
      return logId;
    }

    private UUID historyId() {
      return historyId;
    }

    private @Nullable Backup previousBackup() {
      return previousBackup;
    }

    private Backup lastBackup() {
      return lastBackup;
    }

    private long untilPosition() {
      return untilPosition;
    }

    /** Records that the run's log was restored through {@code index}. */
    private void restoredThrough(final long index) {
      restoredThroughIndex = index;
    }

    /** The last index restored from the run's log. */
    private long restoredThroughIndex() {
      if (restoredThroughIndex < 0) {
        throw new IllegalStateException("Expected the run's log to be restored, but it was not");
      }
      return restoredThroughIndex;
    }

    /**
     * The checkpoint positions of the run's backups that its log continues past, in order: those of
     * every backup but the last, and the last one's if the run continues past it up to a marker. A
     * legacy backup the run continues is not among them, as the restored journal already ends at
     * its checkpoint.
     */
    private List<Long> checkpoints() {
      final var lastDescriptor = lastBackup.descriptor();
      if (lastDescriptor.historyId().isEmpty()
          || untilPosition <= lastDescriptor.checkpointPosition()) {
        return checkpoints;
      }
      final var continuedPast = new ArrayList<>(checkpoints);
      continuedPast.add(lastDescriptor.checkpointPosition());
      return continuedPast;
    }

    private String describeBackups() {
      return firstBackup == lastBackup
          ? "backup " + firstBackup.id()
          : "backups %s to %s".formatted(firstBackup.id(), lastBackup.id());
    }
  }

  /**
   * Appends streamed entries to the restored journal, each at the index it has in the log, and
   * checks that the first record is at {@code expectedFirstPosition}, unless it is negative. Each
   * of {@code checkpoints}, the positions where one backup of the run ends and the next backup or
   * the log up to a marker after it begins, must be the last record of an entry, and the next
   * record must directly follow it.
   */
  private static final class StreamedEntryAppender implements Consumer<BackupSegmentEntryView> {
    private final Journal journal;
    private final Deque<Long> checkpoints;
    private final RaftEntryReader entryReader = new RaftEntryReader();
    private long expectedFirstPosition;

    private StreamedEntryAppender(
        final Journal journal, final long expectedFirstPosition, final List<Long> checkpoints) {
      this.journal = journal;
      this.expectedFirstPosition = expectedFirstPosition;
      this.checkpoints = new ArrayDeque<>(checkpoints);
    }

    @Override
    public void accept(final BackupSegmentEntryView entry) {
      final long expectedIndex = journal.getLastIndex() + 1;
      if (entry.index() != expectedIndex) {
        throw new IllegalStateException(
            "Expected the streamed log to continue the restored journal at index %d, but got entry %d"
                .formatted(expectedIndex, entry.index()));
      }
      if (entry.asqn() != SegmentedJournal.ASQN_IGNORE) {
        if (expectedFirstPosition >= 0 && entry.asqn() != expectedFirstPosition) {
          throw new IllegalStateException(
              "Expected the streamed log to continue at position %d after the previous backup, but entry %d starts at position %d"
                  .formatted(expectedFirstPosition, entry.index(), entry.asqn()));
        }
        expectedFirstPosition = -1;
        passCheckpoint(entry);
      }
      journal.append(entry.asqn(), new DirectBufferWriter(entry.data()));
    }

    private void passCheckpoint(final BackupSegmentEntryView entry) {
      final Long checkpoint = checkpoints.peekFirst();
      if (checkpoint == null) {
        return;
      }
      if (entry.asqn() > checkpoint) {
        throw new IllegalStateException(
            "Expected the streamed log to hold the checkpoint record at position %d, but entry %d starts at position %d"
                .formatted(checkpoint, entry.index(), entry.asqn()));
      }
      final long lastPosition = lastRecordPosition(entryReader, entry.data());
      if (lastPosition > checkpoint) {
        throw new IllegalStateException(
            "Expected the checkpoint record at position %d to end an entry, but entry %d holds positions %d to %d"
                .formatted(checkpoint, entry.index(), entry.asqn(), lastPosition));
      }
      if (lastPosition == checkpoint) {
        checkpoints.pollFirst();
        expectedFirstPosition = checkpoint + 1;
      }
    }

    private void requireCheckpointsPassed() {
      if (!checkpoints.isEmpty()) {
        throw new IllegalStateException(
            "Expected the streamed log to hold the checkpoint records at positions %s, but it ended before them"
                .formatted(checkpoints));
      }
    }
  }

  @FunctionalInterface
  public interface BackupValidator {
    BackupStatus validateStatus(BackupStatus status) throws BackupNotValidException;

    static BackupValidator none() {
      return status -> status;
    }

    class BackupNotValidException extends RuntimeException {
      public BackupNotValidException(final BackupStatus status, final String message) {
        super("Backup is not valid: " + message + ". Backup status: " + status);
      }
    }
  }
}
