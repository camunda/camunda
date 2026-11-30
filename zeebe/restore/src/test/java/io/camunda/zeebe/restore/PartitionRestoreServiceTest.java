/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.mock;

import io.atomix.cluster.BrokerMemberId;
import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.atomix.raft.cluster.RaftMember;
import io.atomix.raft.cluster.RaftMember.Type;
import io.atomix.raft.cluster.impl.DefaultRaftMember;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.storage.RaftStorage;
import io.atomix.raft.storage.log.entry.ConfigurationEntry;
import io.atomix.raft.storage.log.entry.SerializedApplicationEntry;
import io.atomix.raft.storage.serializer.RaftEntrySBESerializer;
import io.atomix.raft.storage.system.Configuration;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.management.BackupService;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.journal.file.SegmentedJournal;
import io.camunda.zeebe.logstreams.log.LogStreamWriter.WriteFailure;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.restore.PartitionRestoreService.BackupValidator;
import io.camunda.zeebe.restore.PartitionRestoreService.BackupValidator.BackupNotValidException;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.SnapshotException.CorruptedSnapshotException;
import io.camunda.zeebe.snapshots.SnapshotFilesInfo;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.agrona.concurrent.UnsafeBuffer;
import org.assertj.core.groups.Tuple;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 60)
class PartitionRestoreServiceTest {

  private static ActorScheduler actorScheduler;
  private static final String SNAPSHOT_FILE_NAME = "file1";
  @TempDir Path dataDirectory;
  @TempDir Path dataDirectoryToRestore;
  @TempDir Path otherCopyDirectory;
  @TempDir Path otherDataDirectoryToRestore;
  @AutoClose MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private TestRestorableBackupStore backupStore;
  private SegmentedJournal journal;
  private PartitionRestoreService restoreService;
  private RaftPartition raftPartition;
  private FileBasedSnapshotStore snapshotStore;
  private BackupService backupService;
  private final int nodeId = 1;
  private final int partitionId = 1;
  private final long entryTerm = 3;
  private final RaftEntrySBESerializer serializer = new RaftEntrySBESerializer();

  @BeforeAll
  static void beforeAll() {
    actorScheduler = ActorScheduler.newActorScheduler().build();
    actorScheduler.start();
  }

  @AfterAll
  static void afterAll() throws ExecutionException, InterruptedException {
    actorScheduler.stop().get();
  }

  @BeforeEach
  void setUp() {
    backupStore = new TestRestorableBackupStore();

    snapshotStore =
        new FileBasedSnapshotStore(
            0, partitionId, dataDirectory, snapshotPath -> SnapshotFilesInfo.none(), meterRegistry);
    actorScheduler.submitActor(snapshotStore, SchedulingHints.IO_BOUND);

    final var partitionMetadata =
        new PartitionMetadata(
            new PartitionId("raft", partitionId),
            Set.of(MemberId.from("0"), MemberId.from("1"), MemberId.from("2")),
            Map.of(),
            1,
            new MemberId("1"));
    raftPartition =
        new RaftPartition(partitionMetadata, null, dataDirectoryToRestore.toFile(), meterRegistry);
    restoreService =
        new PartitionRestoreService(
            backupStore,
            raftPartition,
            nodeId,
            snapshotPath -> SnapshotFilesInfo.none(),
            meterRegistry,
            true);

    journal =
        SegmentedJournal.builder(meterRegistry)
            .withDirectory(dataDirectory.toFile())
            .withName(raftPartition.name())
            .withMetaStore(mock(JournalMetaStore.class))
            .build();

    backupService =
        new BackupService(
            BrokerMemberId.from(nodeId),
            new PartitionId("raft", partitionId),
            backupStore,
            snapshotStore,
            dataDirectory,
            // RaftPartitions implements this interface, but the RaftServer is not started
            index -> CompletableFuture.completedFuture(journal.getTailSegments(index)),
            meterRegistry,
            (context, entries, source) -> Either.left(WriteFailure.CLOSED),
            null,
            null);
    actorScheduler.submitActor(backupService);
  }

  @AfterEach
  void afterEach() {
    backupService.close();
    snapshotStore.close();
  }

  @Test
  void shouldRestoreToDataDirectory() throws IOException, FlushException {
    // given
    // write something to the journal
    appendRecord(1, "data");
    appendRecord(2, "data");
    appendRecord(3, "data");
    appendRecord(4, "checkpoint");
    appendRecord(5, "data");
    appendRecord(6, "data");

    // take a snapshot
    final var snapshot = takeSnapshot(2, 3);

    // take backup
    final long backupId = 2;
    final var backup = takeBackup(backupId, 4);

    // when
    restoreService.restore(backupId, BackupValidator.none());

    // then
    assertThat(dataDirectoryToRestore).isNotEmptyDirectory();

    // restore copies the records into a new journal, so its segment files can be named differently
    assertThat(restoredRecords())
        .describedAs("All records up to the checkpoint have been restored")
        .containsExactlyElementsOf(
            records(journal).stream().filter(record -> record.asqn() <= 4).toList());

    final Path snapshotsDirectory = dataDirectoryToRestore.resolve("snapshots");
    assertThat(snapshotsDirectory.toFile())
        .describedAs("Snapshot directory is created and snapshot checksum is restored.")
        .exists()
        .isDirectoryContaining("regex:.*/" + backup.descriptor().snapshotId().orElseThrow())
        .isDirectoryContaining("regex:.*/" + snapshot.getId() + ".checksum");

    final Set<String> expectedSnapshotFiles = getRegularFiles(snapshot.getPath());
    final Set<String> restoredSnapshotFiles =
        getRegularFiles(snapshotsDirectory.resolve(snapshot.getId()));
    assertThat(restoredSnapshotFiles)
        .describedAs("All snapshot files has been restored")
        .containsExactlyInAnyOrderElementsOf(expectedSnapshotFiles);
  }

  @Test
  void shouldFailToRestoreWhenCheckpointPositionNotFound() {
    // given
    // journal without record at checkpointPosition
    appendRecord(1, "data");
    appendRecord(2, "data");

    takeSnapshot(1, 2);

    final long backupId = 1;
    takeBackup(backupId, 5);

    // when - then
    assertThatThrownBy(() -> restoreService.restore(backupId, new ValidatePartitionCount(1)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Cannot find a record at checkpoint position");
  }

  @Test
  void shouldFailToRestoreWhenSnapshotIsCorrupted() throws IOException {
    // given
    appendRecord(1, "data");
    appendRecord(2, "data");
    appendRecord(4, "checkpoint");

    takeSnapshot(1, 2);

    final long backupId = 2;
    final var backup = takeBackup(backupId, 4);

    // corrupt backup snapshot
    Files.write(
        backup.snapshot().namedFiles().get(SNAPSHOT_FILE_NAME),
        "corrupted".getBytes(),
        StandardOpenOption.APPEND);

    // when - then
    assertThatThrownBy(() -> restoreService.restore(backupId, new ValidatePartitionCount(1)))
        .isInstanceOf(CorruptedSnapshotException.class);
  }

  @Test
  void shouldFailToRestoreWhenPartitionCountIsDifferent() {
    // given
    appendRecord(1, "data");
    appendRecord(2, "data");
    appendRecord(3, "data");
    appendRecord(4, "checkpoint");

    takeSnapshot(2, 3);

    final long backupId = 1;
    takeBackup(backupId, 4);

    // when - then
    assertThatThrownBy(() -> restoreService.restore(backupId, new ValidatePartitionCount(2)))
        .isInstanceOf(BackupNotValidException.class)
        .hasMessageContaining("Expected backup to have 2 partitions, but has 1");
  }

  @ParameterizedTest(name = "up to position {0}")
  @ValueSource(longs = {5, 6, 8})
  void shouldRestoreUpToTheCheckpointPositionInTheLastBackup(final long checkpointPosition)
      throws Exception {
    // given - backups at positions 4 and 8 with a marker at 6 between them; the restore can end
    // anywhere from the first position after the previous backup up to the last backup's own
    appendRecord(1, "data");
    appendRecord(2, "data");
    appendRecord(3, "data");
    appendRecord(4, "checkpoint");
    takeSnapshot(2, 3);
    takeBackup(1, 4);
    appendRecord(5, "data");
    appendRecord(6, "marker");
    appendRecord(7, "data");
    appendRecord(8, "checkpoint");
    takeBackup(2, 8);

    // when
    restoreService.restore(restoreUpTo(checkpointPosition, 1L, 2L), BackupValidator.none());

    // then
    assertThat(lastRestoredPosition()).isEqualTo(checkpointPosition);
  }

  @Test
  void shouldRestoreTheOnlyBackupUpToItsCheckpointPosition() throws Exception {
    // given
    appendRecord(1, "data");
    appendRecord(2, "data");
    appendRecord(3, "checkpoint");
    takeSnapshot(1, 2);
    takeBackup(1, 3);

    // when
    restoreService.restore(restoreUpTo(3, 1L), BackupValidator.none());

    // then
    assertThat(lastRestoredPosition()).isEqualTo(3);
  }

  @Test
  void shouldDeleteStaleUploadProgressFileOnRestore() throws Exception {
    // given
    appendRecord(1, "data");
    appendRecord(2, "data");
    appendRecord(3, "checkpoint");
    takeSnapshot(1, 2);
    takeBackup(1, 3);

    final var staleProgress = FileUploadProgress.open(dataDirectoryToRestore);
    staleProgress.advance(UploadedPosition.of("old-history", 999, 9999, true));
    assertThat(dataDirectoryToRestore.resolve(FileUploadProgress.PROGRESS_FILE_NAME))
        .isRegularFile();

    // when
    restoreService.restore(restoreUpTo(3, 1L), BackupValidator.none());

    // then
    assertThat(dataDirectoryToRestore.resolve(FileUploadProgress.PROGRESS_FILE_NAME))
        .doesNotExist();
    assertThat(FileUploadProgress.open(dataDirectoryToRestore).current()).isEmpty();
  }

  @Test
  void shouldStoreRestoredMembersWhenLogMembershipExcludesAMember() throws Exception {
    // given
    appendRecord(1, "data");
    appendConfiguration(List.of("0", "1"), List.of());
    appendRecord(2, "data");
    appendRecord(3, "checkpoint");
    takeSnapshot(1, 1);
    takeBackup(1, 3);

    // when
    restoreService.restore(1, BackupValidator.none());

    // then
    assertThat(storedConfiguration()).isNotNull().satisfies(this::hasRestoredMembers);
  }

  @Test
  void shouldStoreRestoredMembersWhenRestoringIntoASmallerCluster() throws Exception {
    // given
    appendRecord(1, "data");
    appendConfiguration(List.of("14", "15", "16"), List.of());
    appendRecord(2, "data");
    appendRecord(3, "checkpoint");
    takeSnapshot(1, 1);
    takeBackup(1, 3);

    // when
    restoreService.restore(1, BackupValidator.none());

    // then
    assertThat(storedConfiguration()).isNotNull().satisfies(this::hasRestoredMembers);
  }

  @Test
  void shouldStoreRestoredMembersWhenLogEndsInJointConsensus() throws Exception {
    // given
    appendRecord(1, "data");
    appendConfiguration(List.of("0", "1", "3"), List.of("0", "1", "2"));
    appendRecord(2, "checkpoint");
    takeSnapshot(1, 1);
    takeBackup(1, 2);

    // when
    restoreService.restore(1, BackupValidator.none());

    // then
    assertThat(storedConfiguration()).isNotNull().satisfies(this::hasRestoredMembers);
  }

  @Test
  void shouldStoreRestoredMembersWhenRestoringFromSeveralBackups() throws Exception {
    // given
    appendRecord(1, "data");
    appendConfiguration(List.of("0", "1"), List.of());
    appendRecord(2, "checkpoint");
    takeSnapshot(1, 1);
    takeBackup(1, 2);
    appendRecord(3, "data");
    appendRecord(4, "checkpoint");
    takeBackup(2, 4);

    // when
    restoreService.restore(restoreUpTo(4, 1L, 2L), BackupValidator.none());

    // then
    assertThat(storedConfiguration()).isNotNull().satisfies(this::hasRestoredMembers);
  }

  @Test
  void shouldStoreRestoredMembersWhenLogHasNoConfigurationEntry() throws Exception {
    // given
    appendRecord(1, "data");
    appendRecord(2, "data");
    appendRecord(3, "checkpoint");
    takeSnapshot(1, 1);
    takeBackup(1, 3);

    // when
    restoreService.restore(1, BackupValidator.none());

    // then
    assertThat(storedConfiguration()).isNotNull().satisfies(this::hasRestoredMembers);
  }

  @Test
  void shouldStoreTheSameConfigurationFromCopiesWithDifferentLogPrefixes() throws Exception {
    // given
    appendRecord(1, "data");
    appendConfiguration(List.of("0", "1"), List.of());
    appendRecord(2, "data");
    appendRecord(3, "checkpoint");
    takeSnapshot(1, 1);
    final var copyWithEntry = takeBackup(1, 3);
    final var copyWithoutEntry =
        copyWithShorterLog(copyWithEntry, new BackupIdentifierImpl(nodeId + 1, partitionId, 1));
    final var otherBackupStore = new TestRestorableBackupStore();
    otherBackupStore.save(copyWithoutEntry);
    final var otherPartition =
        new RaftPartition(
            raftPartition.partitionMetadata(),
            null,
            otherDataDirectoryToRestore.toFile(),
            meterRegistry);
    final var otherRestoreService =
        new PartitionRestoreService(
            otherBackupStore,
            otherPartition,
            nodeId + 1,
            snapshotPath -> SnapshotFilesInfo.none(),
            meterRegistry,
            true);

    // when
    restoreService.restore(1, BackupValidator.none());
    otherRestoreService.restore(1, BackupValidator.none());

    // then
    final var fromCopyWithEntry = storedConfiguration(dataDirectoryToRestore);
    final var fromCopyWithoutEntry = storedConfiguration(otherDataDirectoryToRestore);
    assertThat(fromCopyWithEntry).isNotNull().satisfies(this::hasRestoredMembers);
    assertThat(fromCopyWithoutEntry)
        .isNotNull()
        .extracting(Configuration::index, Configuration::term, Configuration::time)
        .containsExactly(
            fromCopyWithEntry.index(), fromCopyWithEntry.term(), fromCopyWithEntry.time());
    assertThat(members(fromCopyWithoutEntry)).isEqualTo(members(fromCopyWithEntry));
  }

  @Test
  void shouldRestoreTheCopyOfTheLowestNodeWhenSeveralNodesHoldTheBackup() throws Exception {
    // given
    appendRecord(1, "data");
    appendRecord(2, "checkpoint");
    takeSnapshot(1, 1);
    final var backup = takeBackup(1, 2);
    final var higherNodeCopy = new BackupIdentifierImpl(nodeId + 1, partitionId, 1);
    backupStore.save(
        new BackupImpl(higherNodeCopy, backup.descriptor(), backup.snapshot(), backup.segments()));

    // when
    restoreService.restore(1, BackupValidator.none());

    // then
    assertThat(backupStore.restoredIds).containsExactly(backup.id());
  }

  @Test
  void shouldOrderTheBackupCopiesByZoneBeforeTheNode() throws Exception {
    // given
    appendRecord(1, "data");
    appendRecord(2, "checkpoint");
    takeSnapshot(1, 1);
    final var backup = takeBackup(1, 2);
    final var zonedCopyOfLowerNode = new BackupIdentifierImpl(nodeId - 1, "zone-a", partitionId, 1);
    backupStore.save(
        new BackupImpl(
            zonedCopyOfLowerNode, backup.descriptor(), backup.snapshot(), backup.segments()));

    // when
    restoreService.restore(1, BackupValidator.none());

    // then
    assertThat(backupStore.restoredIds).containsExactly(backup.id());
  }

  @Test
  void shouldNotStoreConfigurationWhenStoringRestoredMembersIsDisabled() throws Exception {
    // given
    appendRecord(1, "data");
    appendConfiguration(List.of("0", "1"), List.of());
    appendRecord(2, "data");
    appendRecord(3, "checkpoint");
    takeSnapshot(1, 1);
    takeBackup(1, 3);
    final var service =
        new PartitionRestoreService(
            backupStore,
            raftPartition,
            nodeId,
            snapshotPath -> SnapshotFilesInfo.none(),
            meterRegistry,
            false);

    // when
    service.restore(1, BackupValidator.none());

    // then
    assertThat(dataDirectoryToRestore.resolve(raftPartition.name() + ".conf")).doesNotExist();
    assertThat(dataDirectoryToRestore.resolve(raftPartition.name() + ".meta")).doesNotExist();
  }

  private void hasRestoredMembers(final Configuration configuration) {
    final var lastRestoredRecord = restoredRecords().getLast();
    assertThat(configuration.index()).isEqualTo(lastRestoredRecord.index());
    assertThat(configuration.term()).isEqualTo(entryTerm);
    assertThat(configuration.force()).isFalse();
    assertThat(configuration.oldMembers()).isEmpty();
    assertThat(configuration.newMembers())
        .extracting(member -> member.memberId().id(), RaftMember::getType)
        .containsExactlyInAnyOrder(
            tuple("0", Type.ACTIVE), tuple("1", Type.ACTIVE), tuple("2", Type.ACTIVE));
  }

  private static List<Tuple> members(final Configuration configuration) {
    return configuration.newMembers().stream()
        .map(member -> tuple(member.memberId().id(), member.getType(), member.getLastUpdated()))
        .toList();
  }

  /**
   * Builds a copy of the same checkpoint from another broker. Its log starts after the
   * configuration entry, but ends at the same checkpoint record with the same index and term.
   */
  private Backup copyWithShorterLog(final Backup backup, final BackupIdentifierImpl copyId)
      throws IOException, FlushException {
    try (final var shorterJournal =
            SegmentedJournal.builder(meterRegistry)
                .withDirectory(otherCopyDirectory.toFile())
                .withName(raftPartition.name())
                .withMetaStore(mock(JournalMetaStore.class))
                .build();
        final var reader = journal.openReader()) {
      reader.seekToLast();
      final var checkpoint = reader.next();
      shorterJournal.reset(checkpoint.index());
      shorterJournal.append(checkpoint.asqn(), new DirectBufferWriter(checkpoint.data()));
      shorterJournal.flush();
    }
    final Map<String, Path> segments;
    try (final var files = Files.list(otherCopyDirectory)) {
      segments =
          files
              .filter(file -> file.getFileName().toString().endsWith(".log"))
              .collect(Collectors.toMap(file -> file.getFileName().toString(), file -> file));
    }
    return new BackupImpl(
        copyId, backup.descriptor(), backup.snapshot(), new NamedFileSetImpl(segments));
  }

  private Configuration storedConfiguration() {
    return storedConfiguration(dataDirectoryToRestore);
  }

  private Configuration storedConfiguration(final Path directory) {
    final var storage =
        RaftStorage.builder(meterRegistry)
            .withPrefix(raftPartition.name())
            .withPartitionId(partitionId)
            .withDirectory(directory.toFile())
            .build();
    try (final var metaStore = storage.openMetaStore()) {
      return metaStore.loadConfiguration();
    }
  }

  private void appendConfiguration(
      final Collection<String> newMembers, final Collection<String> oldMembers) {
    final var entry =
        new ConfigurationEntry(
            Instant.now().toEpochMilli(), raftMembers(newMembers), raftMembers(oldMembers));
    journal.append(entry.toSerializable(entryTerm - 1, serializer));
  }

  private static List<RaftMember> raftMembers(final Collection<String> ids) {
    return ids.stream()
        .<RaftMember>map(id -> new DefaultRaftMember(MemberId.from(id), Type.ACTIVE, Instant.now()))
        .toList();
  }

  private static PartitionRestore restoreUpTo(
      final long checkpointPosition, final Long... backupIds) {
    return new PartitionRestore(
        new TreeSet<>(List.of(backupIds)), OptionalLong.of(checkpointPosition));
  }

  private long lastRestoredPosition() {
    try (final var restoredJournal =
            SegmentedJournal.builder(meterRegistry)
                .withDirectory(dataDirectoryToRestore.toFile())
                .withName(raftPartition.name())
                .withMetaStore(mock(JournalMetaStore.class))
                .build();
        final var reader = restoredJournal.openReader()) {
      reader.seekToLast();
      return reader.next().asqn();
    }
  }

  private List<RestoredRecord> restoredRecords() {
    try (final var restoredJournal =
        SegmentedJournal.builder(meterRegistry)
            .withDirectory(dataDirectoryToRestore.toFile())
            .withName(raftPartition.name())
            .withMetaStore(mock(JournalMetaStore.class))
            .build()) {
      return records(restoredJournal);
    }
  }

  private static List<RestoredRecord> records(final SegmentedJournal journal) {
    final var records = new ArrayList<RestoredRecord>();
    try (final var reader = journal.openReader()) {
      while (reader.hasNext()) {
        final var record = reader.next();
        records.add(
            new RestoredRecord(
                record.index(), record.asqn(), BufferUtil.bufferAsString(record.data())));
      }
    }
    return records;
  }

  private Set<String> getRegularFiles(final Path directory) throws IOException {
    final Set<String> restoredSegmentFiles;
    try (final var stream = Files.list(directory)) {
      restoredSegmentFiles =
          stream
              .filter(Files::isRegularFile)
              .map(path -> path.getFileName().toString())
              .collect(Collectors.toSet());
    }
    return restoredSegmentFiles;
  }

  private Backup takeBackup(final long backupId, final long checkpointPosition) {
    final var backup =
        backupStore.waitForBackup(new BackupIdentifierImpl(nodeId, partitionId, backupId));
    final var descriptor =
        new BackupDescriptorImpl(
            checkpointPosition,
            1, // Use partition count of 1 for tests
            "test",
            Instant.now(),
            CheckpointType.MANUAL_BACKUP);
    backupService.takeBackup(backupId, descriptor);
    return backup.orTimeout(30, TimeUnit.SECONDS).join();
  }

  private void appendRecord(final long asqn, final String data) {
    final var entry = new SerializedApplicationEntry(asqn, asqn, new UnsafeBuffer(data.getBytes()));
    journal.append(asqn, entry.toSerializable(entryTerm, serializer));
  }

  private PersistedSnapshot takeSnapshot(final long index, final long lastWrittenPosition) {
    final var transientSnapshot = snapshotStore.newTransientSnapshot(index, 1, 1, 1, false).get();
    transientSnapshot.take(
        path -> {
          try {
            FileUtil.ensureDirectoryExists(path);

            Files.write(
                path.resolve(SNAPSHOT_FILE_NAME),
                "This is the content".getBytes(),
                CREATE_NEW,
                StandardOpenOption.WRITE);
          } catch (final IOException e) {
            throw new UncheckedIOException(e);
          }
        });

    return transientSnapshot
        .withLastFollowupEventPosition(lastWrittenPosition)
        .withMaxExportedPosition(lastWrittenPosition)
        .persist()
        .join();
  }

  private record RestoredRecord(long index, long asqn, String data) {}
}
