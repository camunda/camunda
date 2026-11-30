/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.atomix.cluster.MemberId;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.serializer.RaftEntrySBESerializer;
import io.atomix.raft.storage.system.Configuration;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard.CheckpointPattern;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.Journal;
import io.camunda.zeebe.journal.JournalMetaStore.InMemory;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.file.SegmentedJournal;
import io.camunda.zeebe.restore.RestoreFailure.BackupStoreFailure;
import io.camunda.zeebe.restore.RestoreFailure.InvalidArgument;
import io.camunda.zeebe.snapshots.CRC32CChecksumProvider;
import io.camunda.zeebe.snapshots.RestorableSnapshotStore;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Restores a backup from the given {@link io.camunda.zeebe.backup.api.BackupStore}. */
public class PartitionRestoreService {
  private static final Logger LOG = LoggerFactory.getLogger(PartitionRestoreService.class);
  private static final Comparator<BackupStatus> BACKUP_COPY_ORDER =
      Comparator.comparing(
              (BackupStatus status) -> status.id().zone(),
              Comparator.nullsFirst(Comparator.naturalOrder()))
          .thenComparingInt(status -> status.id().nodeId());
  // Every replica must store the same time, but the copies can hold different configuration
  // entries. Raft uses the time only as information, and the time must be positive.
  private static final long RESTORED_CONFIGURATION_TIME = 1L;
  final BackupStore backupStore;
  final int partitionId;

  final Path rootDirectory;
  private final RaftPartition partition;
  private final int brokerId;
  private final CRC32CChecksumProvider checksumProvider;
  private final MeterRegistry meterRegistry;
  private final boolean storeRestoredMembers;

  /**
   * @param storeRestoredMembers whether the restore stores the members of {@code partition} as the
   *     Raft configuration. Enable it only when the brokers start the partition on these members.
   *     Else Raft and the topology disagree on the members. See {@link
   *     #storeRestoredConfiguration}.
   */
  public PartitionRestoreService(
      final BackupStore backupStore,
      final RaftPartition partition,
      final int brokerId,
      final CRC32CChecksumProvider checksumProvider,
      final MeterRegistry meterRegistry,
      final boolean storeRestoredMembers) {
    this.backupStore = backupStore;
    partitionId = partition.id().id();
    rootDirectory = partition.dataDirectory().toPath();
    this.partition = partition;
    this.brokerId = brokerId;
    this.checksumProvider = Objects.requireNonNull(checksumProvider);
    this.meterRegistry = meterRegistry;
    this.storeRestoredMembers = storeRestoredMembers;
  }

  /**
   * Downloads a single backup and restores it to the partition's data directory. The backup is
   * truncated to the checkpoint position.
   */
  public void restore(final long backupId, final BackupValidator validator)
      throws IOException, FlushException {
    restore(new long[] {backupId}, validator);
  }

  /**
   * Downloads backups, restores them to the partition's data directory. Backups are truncated to
   * checkpoint positions.
   *
   * @param backupIds ids of the backups to restore from
   */
  public void restore(final long[] backupIds, final BackupValidator validator)
      throws IOException, FlushException {
    restore(findBackups(backupStore, partitionId, backupIds, validator));
  }

  /**
   * Downloads the given backups and restores them to the partition's data directory, as {@link
   * #restore(long[], BackupValidator)} does once it found them.
   *
   * @param backups the backup of each backup id, as {@link #findBackups} finds them
   */
  public void restore(final SortedMap<Long, BackupIdentifier> backups)
      throws IOException, FlushException {
    if (!FileUtil.isEmpty(rootDirectory)) {
      LOG.error(
          "Partition's data directory {} is not empty. Aborting restore to avoid overwriting data. Please restart with a clean directory.",
          rootDirectory);
      throw new DirectoryNotEmptyException(rootDirectory.toString());
    }
    try (final var restoredJournal =
        SegmentedJournal.builder(partition.getMeterRegistry())
            .withDirectory(rootDirectory.toFile())
            .withName(partition.name())
            .withMetaStore(new InMemory())
            .build()) {
      Backup previousBackup = null;
      for (final var entry : backups.entrySet()) {
        final var restoreTarget =
            rootDirectory.resolve(
                "restoring-partition" + partitionId + "-backup-" + entry.getKey());
        FileUtil.ensureDirectoryExists(restoreTarget);
        final var backup = download(entry.getValue(), restoreTarget);
        if (previousBackup == null) {
          // Only take the first snapshot, all others are redundant because we have the full log.
          moveSnapshotFiles(backup);
        }
        copyBetweenCheckpoints(previousBackup, backup, restoreTarget, restoredJournal);
        previousBackup = backup;
        FileUtil.deleteFolder(restoreTarget);
      }
      restoredJournal.flush();
      if (storeRestoredMembers) {
        storeRestoredConfiguration(restoredJournal);
      }
    }

    // TODO: As an additional consistency check:
    // - Validate journal.firstIndex <= snapshotIndex + 1
    // - Verify journal.lastEntry.asqn == checkpointPosition
  }

  /**
   * Finds the completed backup of each of the given ids for the partition, without writing
   * anything. Its failures name their reason, and the restore app promises a caller that a failure
   * with a reason left the data directory untouched, so the restore finds the backups of every
   * partition before it writes to any.
   */
  public static SortedMap<Long, BackupIdentifier> findBackups(
      final BackupStore backupStore,
      final int partitionId,
      final long[] backupIds,
      final BackupValidator validator) {
    validateAndSortBackupIds(backupIds);
    final var backups = new TreeMap<Long, BackupIdentifier>();
    for (final var backupId : backupIds) {
      backups.put(backupId, findValidBackup(backupStore, partitionId, backupId, validator));
    }
    return backups;
  }

  /**
   * Makes Raft use the members that hold the restored data. Without this, Raft takes the members
   * from the newest configuration entry in the restored log. These are the members of the backed up
   * cluster. If they differ from the restored members, a member with data stays inactive, and the
   * partition can lose its leader.
   *
   * <p>The index of the last restored entry is necessary. Raft searches the log only after the
   * index of the stored configuration, so it does not use an older entry.
   *
   * <p>The restore always stores the configuration, also when the log holds no configuration entry.
   * The replicas list the backup copies independently, so they can restore different copies. The
   * copies can have different log prefixes, and only some can hold a configuration entry. But every
   * copy ends at the same checkpoint record, with the same index and term. The members come from
   * the partition metadata. Thus every replica stores the same configuration.
   *
   * <p>A configuration index without a log entry is safe here. Every restored entry is committed,
   * and all members store the same configuration before one of them starts. See
   * https://github.com/camunda/camunda/issues/60088.
   */
  private void storeRestoredConfiguration(final Journal restoredJournal) {
    final long lastIndex;
    final long lastTerm;
    try (final var reader = restoredJournal.openReader()) {
      reader.seekToLast();
      if (!reader.hasNext()) {
        throw new IllegalStateException(
            "Expected the restored log of partition %d to hold the checkpoint record, but it is empty"
                .formatted(partitionId));
      }
      final var record = reader.next();
      lastIndex = record.index();
      lastTerm = new RaftEntrySBESerializer().readRaftLogEntry(record.data()).term();
    }

    // A fixed member order makes the stored configuration the same on every replica
    final var members =
        partition.members().stream()
            .sorted(Comparator.comparing(MemberId::id))
            .<RaftMember>map(
                member ->
                    new DefaultRaftMember(
                        member, Type.ACTIVE, Instant.ofEpochMilli(RESTORED_CONFIGURATION_TIME)))
            .toList();
    final var configuration =
        new Configuration(lastIndex, lastTerm, RESTORED_CONFIGURATION_TIME, members);
    LOG.info(
        "The restore stores the configuration {} of the restored members for partition {}. Raft then ignores the configuration entries in the restored log.",
        configuration,
        partitionId);
    final var storage =
        RaftStorage.builder(meterRegistry)
            .withPrefix(partition.name())
            .withPartitionId(partitionId)
            .withDirectory(rootDirectory.toFile())
            .build();
    try (final var metaStore = storage.openMetaStore()) {
      metaStore.storeConfiguration(configuration);
    }
  }

  /** Ensures that we have a valid array of backup ids. */
  private static void validateAndSortBackupIds(final long[] backupIds) {
    if (backupIds.length == 0) {
      throw new InvalidArgument("No backups to restore");
    }

    for (final long backupId : backupIds) {
      if (backupId < 0) {
        throw new InvalidArgument("Backup id must not be negative but was " + backupId);
      }
    }
    Arrays.sort(backupIds);
  }

  /**
   * This copies records from the journal in the source directory to the target journal. Records
   * outside of the checkpoint range <code>(previousBackup.checkpointPosition,
   * sourceBackup.checkpointPosition]</code> are skipped.
   *
   * <p>If this is the first backup we are restoring, the target journal will be reset to match the
   * index of the source journal.
   */
  private void copyBetweenCheckpoints(
      final Backup previousBackup,
      final Backup sourceBackup,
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
        skipOverCheckpoint(sourceReader, previousBackup.descriptor().checkpointPosition());
      }

      if (previousBackup == null) {
        LOG.debug(
            "Resetting target journal to index {} to match source journal",
            sourceReader.getNextIndex());
        targetJournal.reset(sourceReader.getNextIndex());
      }

      copyUntilCheckpoint(
          targetJournal, sourceReader, sourceBackup.descriptor().checkpointPosition());
    }
  }

  private static void skipOverCheckpoint(
      final JournalReader reader, final long checkpointPosition) {
    reader.seekToAsqn(checkpointPosition);
    if (!reader.hasNext()) {
      failedToFindCheckpointRecord(checkpointPosition, reader);
    }
    final var record = reader.next();
    if (record.asqn() != checkpointPosition) {
      failedToFindCheckpointRecord(checkpointPosition, reader);
    }
    LOG.debug("Skipped over checkpoint record {} from source journal", record);
  }

  private static void copyUntilCheckpoint(
      final Journal targetJournal,
      final JournalReader sourceReader,
      final long checkpointPosition) {
    final var recordWriter = new DirectBufferWriter();
    while (sourceReader.hasNext()) {
      final var record = sourceReader.next();
      targetJournal.append(record.asqn(), recordWriter.wrap(record.data()));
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

  private void moveSnapshotFiles(final Backup backup) {
    if (backup.descriptor().snapshotId().isEmpty()) {
      return;
    }

    @SuppressWarnings("resource")
    final RestorableSnapshotStore snapshotStore =
        new FileBasedSnapshotStore(
            brokerId,
            partition.id().id(),
            partition.dataDirectory().toPath(),
            checksumProvider,
            meterRegistry);

    try {
      snapshotStore.restore(
          backup.descriptor().snapshotId().orElseThrow(), backup.snapshot().namedFiles());
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private Backup download(final BackupIdentifier backup, final Path tempRestoringDirectory) {
    return backupStore.restore(backup, tempRestoringDirectory).join();
  }

  private static BackupIdentifier findValidBackup(
      final BackupStore backupStore,
      final int partitionId,
      final long checkpointId,
      final BackupValidator validator) {
    LOG.info("Searching for a completed backup with id {}", checkpointId);
    final var statuses = listBackups(backupStore, partitionId, checkpointId);
    // Brokers can hold completed copies with different log prefixes. All replicas must restore the
    // same copy, else they restore different configuration entries.
    final var validStatus =
        statuses.stream()
            .filter(status -> status.statusCode() == BackupStatusCode.COMPLETED)
            .min(BACKUP_COPY_ORDER)
            .orElseThrow(() -> new BackupNotFoundException(checkpointId));
    validator.validateStatus(validStatus);
    return validStatus.id();
  }

  private static Collection<BackupStatus> listBackups(
      final BackupStore backupStore, final int partitionId, final long checkpointId) {
    try {
      return backupStore
          .list(
              new BackupIdentifierWildcardImpl(
                  Optional.empty(), Optional.of(partitionId), CheckpointPattern.of(checkpointId)))
          .join();
    } catch (final CompletionException e) {
      final var cause = e.getCause() != null ? e.getCause() : e;
      throw new BackupStoreFailure(storeFailureReason(cause), cause);
    }
  }

  /**
   * Why the store failed. Each store wraps what went wrong in an exception of its own, so only the
   * parser's exception in the cause chain tells content it could not parse, such as a corrupt
   * backup manifest, apart from the store being unreachable, where retrying may help.
   */
  private static RestoreFailure.Reason storeFailureReason(final Throwable failure) {
    final Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (Throwable current = failure;
        current != null && seen.add(current);
        current = current.getCause()) {
      if (current instanceof JsonProcessingException) {
        return RestoreFailure.Reason.BACKUPS_INCONSISTENT;
      }
    }
    return RestoreFailure.Reason.BACKUP_STORE_UNAVAILABLE;
  }

  @FunctionalInterface
  public interface BackupValidator {
    BackupStatus validateStatus(BackupStatus status) throws BackupNotValidException;

    static BackupValidator none() {
      return status -> status;
    }

    class BackupNotValidException extends RuntimeException implements RestoreFailure {
      public BackupNotValidException(final BackupStatus status, final String message) {
        super("Backup is not valid: " + message + ". Backup status: " + status);
      }

      @Override
      public Reason reason() {
        return Reason.BACKUPS_INCONSISTENT;
      }
    }
  }
}
