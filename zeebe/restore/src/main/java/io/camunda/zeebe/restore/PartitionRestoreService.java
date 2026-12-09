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
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.log.BackupLogException;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.segment.BackupSegmentEntryView;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.Journal;
import io.camunda.zeebe.journal.JournalMetaStore.InMemory;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.file.SegmentedJournal;
import io.camunda.zeebe.snapshots.RestorableSnapshotStore;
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
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.SortedSet;
import java.util.UUID;
import java.util.function.Consumer;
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
  private @Nullable StreamingBackupReader streamingBackupReader;

  public PartitionRestoreService(
      final BackupStore backupStore,
      final RaftPartition partition,
      final int brokerId,
      final SnapshotFileInfoProvider fileInfoProvider,
      final MeterRegistry meterRegistry) {
    this.backupStore = backupStore;
    partitionId = partition.id().number();
    rootDirectory = partition.dataDirectory().toPath();
    this.partition = partition;
    this.brokerId = brokerId;
    this.fileInfoProvider = requireNonNull(fileInfoProvider);
    this.meterRegistry = meterRegistry;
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
      long snapshotIndex = 0;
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
        if (backup.descriptor().historyId().isPresent()) {
          streamedLogId = streamedLogId(backup, streamedLogId);
          if (previousBackup == null) {
            // Only take the first snapshot, all others are redundant because we have the full log.
            snapshotIndex = installArchivedSnapshot(backup, streamedLogId, restoreTarget);
            restoredJournal.reset(snapshotIndex + 1);
          }
          appendStreamedLog(backup, previousBackup, streamedLogId, untilPosition, restoredJournal);
        } else {
          if (previousBackup == null) {
            snapshotIndex = moveSnapshotFiles(backup);
          }
          renameLegacyJournalFiles(restoreTarget);
          copyBetweenCheckpoints(previousBackup, untilPosition, restoreTarget, restoredJournal);
        }
        previousBackup = backup;
        FileUtil.deleteFolder(restoreTarget);
      }
      restoredJournal.flush();
      verifyRestoredJournal(
          restoredJournal, restore.backupIds().first(), snapshotIndex, untilPosition);
    }
  }

  /**
   * Verifies that the restored journal continues the installed snapshot without a gap, starting at
   * index 1 if no snapshot was installed, and ends with the record at the restore position.
   */
  private static void verifyRestoredJournal(
      final Journal restoredJournal,
      final long firstBackupId,
      final long snapshotIndex,
      final long expectedLastPosition) {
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
    try (final var reader = restoredJournal.openReader()) {
      reader.seekToLast();
      final var lastEntry = reader.next();
      if (lastEntry.asqn() != expectedLastPosition) {
        throw new IllegalStateException(
            "Expected the journal restored from backup %d to end with the record at position %d, but its last entry %d is at position %d"
                .formatted(
                    firstBackupId, expectedLastPosition, lastEntry.index(), lastEntry.asqn()));
      }
    }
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
      failedToFindCheckpointRecord(checkpointPosition, reader);
    }
    final long firstIndex = reader.getNextIndex();
    var record = reader.next();
    while (record.asqn() == SegmentedJournal.ASQN_IGNORE && reader.hasNext()) {
      record = reader.next();
    }
    if (record.asqn() != checkpointPosition + 1) {
      failedToFindCheckpointRecord(checkpointPosition, reader);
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
    failedToFindCheckpointRecord(checkpointPosition, sourceReader);
  }

  private static void failedToFindCheckpointRecord(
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
    throw new IllegalStateException(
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
    installSnapshot(snapshotId.get(), backup.snapshot().namedFiles());
    return snapshotIndex(snapshotId.get());
  }

  /**
   * Installs the archived snapshot named by a streaming backup and returns its index, or 0 if the
   * backup has none. The archive's manifest must describe the named snapshot, which must lie on the
   * backup's history before its checkpoint, so that the journal is reset to the index of the
   * snapshot actually installed.
   */
  private long installArchivedSnapshot(
      final Backup backup, final LogId logId, final Path restoreTarget) {
    final var descriptor = backup.descriptor();
    if (descriptor.snapshotId().isEmpty()) {
      return 0;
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
    installSnapshot(snapshotId, downloaded.files());
    return snapshotIndex;
  }

  private void installSnapshot(final String snapshotId, final Map<String, Path> files) {
    @SuppressWarnings("resource")
    final RestorableSnapshotStore snapshotStore =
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
  }

  private static long snapshotIndex(final String snapshotId) {
    return FileBasedSnapshotId.ofFileName(snapshotId).getOrThrow().getIndex();
  }

  /**
   * Appends the log of a streaming backup to the restored journal, from the entry after its last
   * one up to {@code untilPosition}. After a previous backup, whose checkpoint record the journal
   * ends with, the first streamed record must be at the position right after that checkpoint.
   */
  private void appendStreamedLog(
      final Backup backup,
      final @Nullable Backup previousBackup,
      final LogId logId,
      final long untilPosition,
      final Journal restoredJournal) {
    final long fromIndex = restoredJournal.getLastIndex() + 1;
    final long expectedFirstPosition =
        previousBackup == null ? -1 : previousBackup.descriptor().checkpointPosition() + 1;
    try {
      streamingBackupReader(backup)
          .logView()
          .streamUntilPosition(
              logId,
              backup.descriptor().historyId().orElseThrow(),
              fromIndex,
              untilPosition,
              new StreamedEntryAppender(restoredJournal, expectedFirstPosition));
    } catch (final BackupLogException e) {
      throw new IllegalStateException(
          "Failed to restore the log of backup %s from index %d up to position %d: %s"
              .formatted(backup.id(), fromIndex, untilPosition, e.getMessage()),
          e);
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
   * Appends streamed entries to the restored journal, each at the index it has in the log, and
   * checks that the first record is at {@code expectedFirstPosition}, unless it is negative.
   */
  private static final class StreamedEntryAppender implements Consumer<BackupSegmentEntryView> {
    private final Journal journal;
    private long expectedFirstPosition;

    private StreamedEntryAppender(final Journal journal, final long expectedFirstPosition) {
      this.journal = journal;
      this.expectedFirstPosition = expectedFirstPosition;
    }

    @Override
    public void accept(final BackupSegmentEntryView entry) {
      final long expectedIndex = journal.getLastIndex() + 1;
      if (entry.index() != expectedIndex) {
        throw new IllegalStateException(
            "Expected the streamed log to continue the restored journal at index %d, but got entry %d"
                .formatted(expectedIndex, entry.index()));
      }
      if (expectedFirstPosition >= 0 && entry.asqn() != SegmentedJournal.ASQN_IGNORE) {
        if (entry.asqn() != expectedFirstPosition) {
          throw new IllegalStateException(
              "Expected the streamed log to continue at position %d after the previous backup, but entry %d starts at position %d"
                  .formatted(expectedFirstPosition, entry.index(), entry.asqn()));
        }
        expectedFirstPosition = -1;
      }
      journal.append(entry.asqn(), new DirectBufferWriter(entry.data()));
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
