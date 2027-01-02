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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.BackupMetadata;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.log.TestBackupLog;
import io.camunda.zeebe.backup.management.BackupMetadataSyncer;
import io.camunda.zeebe.backup.management.BackupService;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentEntry;
import io.camunda.zeebe.backup.segment.BackupSegmentException;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentLevel;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.DeterministicHistorySupplier;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.journal.file.SegmentedJournal;
import io.camunda.zeebe.logstreams.log.LogStreamWriter.WriteFailure;
import io.camunda.zeebe.protocol.record.ValueType;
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
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.agrona.concurrent.UnsafeBuffer;
import org.assertj.core.groups.Tuple;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(value = 60)
class PartitionRestoreServiceTest {

  private static ActorScheduler actorScheduler;
  private static final String SNAPSHOT_FILE_NAME = "file1";
  private static final String CLUSTER_ID = "cluster";
  private static final String TENANT_ID = "tenant";
  private static final UUID HISTORY_ID = UUID.fromString("01960000-0000-7000-8000-000000000001");
  private static final UUID FORK_ID = UUID.fromString("01960000-0000-7000-8000-000000000002");
  private static final LogId LOG_ID = new LogId(CLUSTER_ID, TENANT_ID, 1);
  private static final Instant ROOT_HISTORY_CREATED_AT = Instant.parse("2026-01-01T00:00:00Z");
  @TempDir Path dataDirectory;
  @TempDir Path dataDirectoryToRestore;
  @TempDir Path otherCopyDirectory;
  @TempDir Path otherDataDirectoryToRestore;
  @AutoClose MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private TestRestorableBackupStore backupStore;
  private final InMemoryObjectStore objectStore = new InMemoryObjectStore();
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
    backupStore.objectStore = objectStore;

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
            RaftMembersSource.TARGET_TOPOLOGY);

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

  @ParameterizedTest(name = "{0}")
  @MethodSource("backedUpMemberships")
  void shouldStoreRestoredMembers(
      final String backedUpMembership, final List<String> newMembers, final List<String> oldMembers)
      throws Exception {
    // given
    appendRecord(1, "data");
    if (newMembers != null) {
      appendConfiguration(newMembers, oldMembers);
    }
    appendRecord(2, "data");
    appendRecord(3, "checkpoint");
    takeSnapshot(1, 1);
    takeBackup(1, 3);

    // when
    restoreService.restore(1, BackupValidator.none());

    // then
    assertThat(storedConfiguration()).isNotNull().satisfies(this::hasRestoredMembers);
  }

  private static Stream<Arguments> backedUpMemberships() {
    return Stream.of(
        Arguments.of("a member is excluded", List.of("0", "1"), List.of()),
        Arguments.of("the backed up cluster is larger", List.of("14", "15", "16"), List.of()),
        Arguments.of(
            "the log ends in joint consensus", List.of("0", "1", "3"), List.of("0", "1", "2")),
        Arguments.of("the log has no configuration entry", null, null));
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
  void shouldStoreTheSameConfigurationFromCopiesWithDifferentLogPrefixes() throws Exception {
    // given
    appendRecord(1, "data");
    appendConfiguration(List.of("0", "1"), List.of());
    appendRecord(2, "data");
    appendRecord(3, "checkpoint");
    takeSnapshot(3, 2);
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
            RaftMembersSource.TARGET_TOPOLOGY);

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
    assertThat(members(fromCopyWithoutEntry))
        .containsExactlyInAnyOrderElementsOf(members(fromCopyWithEntry));
  }

  @Test
  void shouldFailToRestoreWhenTheConfigurationCannotBeStored() throws Exception {
    // given
    appendRecord(1, "data");
    appendRecord(2, "checkpoint");
    takeSnapshot(1, 1);
    takeBackup(1, 2);
    Files.createDirectory(dataDirectoryToRestore.resolve(raftPartition.name() + ".meta"));

    // when - then
    assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
        .hasRootCauseInstanceOf(IOException.class);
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
            RaftMembersSource.BACKED_UP_LOG);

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

  private void appendRecords(final long fromPosition, final long toPosition) {
    appendRecords(journal, fromPosition, toPosition);
  }

  private void appendRecord(final long position, final ValueType valueType) {
    journal.append(
        position,
        new DirectBufferWriter(
            new UnsafeBuffer(TestRaftEntries.applicationEntry(position, 1, valueType))));
  }

  private static void appendRecords(
      final SegmentedJournal journal, final long fromPosition, final long toPosition) {
    for (long position = fromPosition; position <= toPosition; position++) {
      journal.append(
          position,
          new DirectBufferWriter(new UnsafeBuffer(TestRaftEntries.applicationEntry(position, 1))));
    }
  }

  private void appendBatch(final long firstPosition, final int records) {
    appendBatch(journal, firstPosition, records);
  }

  private static void appendBatch(
      final SegmentedJournal journal, final long firstPosition, final int records) {
    journal.append(
        firstPosition,
        new DirectBufferWriter(
            new UnsafeBuffer(TestRaftEntries.applicationEntry(firstPosition, records))));
  }

  private void appendConfiguration() {
    appendConfiguration(journal);
  }

  private static void appendConfiguration(final SegmentedJournal journal) {
    journal.append(
        SegmentedJournal.ASQN_IGNORE,
        new DirectBufferWriter(new UnsafeBuffer(TestRaftEntries.configurationEntry())));
  }

  private List<RestoredRecord> sourceRecords(final long fromIndex, final long toIndex) {
    return records(journal).stream()
        .filter(record -> record.index() >= fromIndex && record.index() <= toIndex)
        .toList();
  }

  /** Uploads the source journal's entries {@code [fromIndex, toIndex]} as one segment object. */
  private void uploadLog(final long fromIndex, final long toIndex) throws IOException {
    uploadLog(HISTORY_ID, fromIndex, toIndex);
  }

  private void uploadLog(final UUID historyId, final long fromIndex, final long toIndex)
      throws IOException {
    uploadLog(historyId, fromIndex, toIndex, BackupSegmentLevel.BROKER);
  }

  /** Uploads the source journal's entries {@code [fromIndex, toIndex]} as one rollup object. */
  private void uploadRollup(final long fromIndex, final long toIndex) throws IOException {
    uploadLog(HISTORY_ID, fromIndex, toIndex, BackupSegmentLevel.ROLLUP);
  }

  private void uploadLog(
      final UUID historyId,
      final long fromIndex,
      final long toIndex,
      final BackupSegmentLevel level)
      throws IOException {
    putRootHistory(historyId);
    objectStore.put(
        BackupSegmentKey.random(LOG_ID, historyId, toIndex).key(),
        segmentBytes(
            historyId, fromIndex, toIndex, BackupSegmentWriter.Options.DEFAULT.withLevel(level)));
  }

  private byte[] segmentBytes(
      final UUID historyId,
      final long fromIndex,
      final long toIndex,
      final BackupSegmentWriter.Options options)
      throws IOException {
    final var out = new ByteArrayOutputStream();
    try (final var reader = journal.openReader();
        final var writer = BackupSegmentWriter.open(out, LOG_ID, historyId, options)) {
      reader.seek(fromIndex);
      for (long index = fromIndex; index <= toIndex; index++) {
        final var record = reader.next();
        final var data = new byte[record.data().capacity()];
        record.data().getBytes(0, data);
        writer.append(BackupSegmentEntry.create(record.index(), record.asqn(), data));
      }
      writer.finish();
    }
    return out.toByteArray();
  }

  private void putFork(
      final UUID historyId, final UUID parentId, final long forkIndex, final long forkPosition) {
    objectStore.put(
        LOG_ID.historyManifestKey(historyId),
        HistoryManifest.fork(
                historyId,
                partitionId,
                parentId,
                forkIndex,
                forkPosition,
                ROOT_HISTORY_CREATED_AT.plusSeconds(1))
            .toJson());
  }

  private void putRootHistory(final UUID historyId) {
    objectStore.put(
        LOG_ID.historyManifestKey(historyId),
        HistoryManifest.root(historyId, partitionId, ROOT_HISTORY_CREATED_AT).toJson());
  }

  /** Stores the partition's backup metadata, naming the cluster its log is uploaded under. */
  private void storeBackupMetadata(final Optional<String> clusterId)
      throws JsonProcessingException {
    final var metadata =
        new BackupMetadata(
            BackupMetadata.VERSION,
            partitionId,
            Instant.now(),
            List.of(),
            List.of(),
            clusterId,
            Optional.of(TENANT_ID));
    backupStore.storeBackupMetadata(
        partitionId, BackupMetadataSyncer.MAPPER.writeValueAsBytes(metadata));
  }

  private SnapshotManifest archiveSnapshot(
      final PersistedSnapshot snapshot, final Optional<UUID> historyId) {
    return new SnapshotArchive(objectStore).uploadIfAbsent(LOG_ID, snapshot, historyId).manifest();
  }

  private void saveStreamingBackup(
      final long backupId, final long checkpointPosition, final Optional<String> snapshotId) {
    saveStreamingBackup(backupId, checkpointPosition, snapshotId, OptionalLong.empty(), HISTORY_ID);
  }

  private void saveStreamingBackup(
      final long backupId,
      final long checkpointPosition,
      final Optional<String> snapshotId,
      final OptionalLong firstLogPosition,
      final UUID historyId) {
    saveStreamingBackup(
        backupId,
        checkpointPosition,
        snapshotId,
        firstLogPosition,
        historyId,
        Optional.of(CLUSTER_ID),
        Optional.of(TENANT_ID));
  }

  private void saveStreamingBackup(
      final long backupId,
      final long checkpointPosition,
      final Optional<String> snapshotId,
      final Optional<String> clusterId,
      final Optional<String> tenantId) {
    saveStreamingBackup(
        backupId,
        checkpointPosition,
        snapshotId,
        OptionalLong.empty(),
        HISTORY_ID,
        clusterId,
        tenantId);
  }

  private void saveStreamingBackup(
      final long backupId,
      final long checkpointPosition,
      final Optional<String> snapshotId,
      final OptionalLong firstLogPosition,
      final UUID historyId,
      final Optional<String> clusterId,
      final Optional<String> tenantId) {
    final var descriptor =
        new BackupDescriptorImpl(
            snapshotId,
            firstLogPosition,
            checkpointPosition,
            1,
            "test",
            Instant.now(),
            CheckpointType.MANUAL_BACKUP,
            Optional.of(historyId),
            clusterId,
            tenantId);
    backupStore.save(
        new BackupImpl(
            new BackupIdentifierImpl(nodeId, partitionId, backupId),
            descriptor,
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of())));
  }

  private void saveLegacyBackup(
      final long backupId, final long checkpointPosition, final Path journalDirectory)
      throws IOException {
    saveLegacyBackup(backupId, checkpointPosition, null, journalDirectory);
  }

  private void saveLegacyBackup(
      final long backupId,
      final long checkpointPosition,
      final @Nullable PersistedSnapshot snapshot,
      final Path journalDirectory)
      throws IOException {
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.ofNullable(snapshot).map(PersistedSnapshot::getId),
            OptionalLong.empty(),
            checkpointPosition,
            1,
            "test",
            Instant.now(),
            CheckpointType.MANUAL_BACKUP);
    final Map<String, Path> segments;
    try (final var files = Files.list(journalDirectory)) {
      segments =
          files.collect(Collectors.toMap(file -> file.getFileName().toString(), file -> file));
    }
    backupStore.save(
        new BackupImpl(
            new BackupIdentifierImpl(nodeId, partitionId, backupId),
            descriptor,
            new NamedFileSetImpl(snapshot == null ? Map.of() : snapshot.files()),
            new NamedFileSetImpl(segments)));
  }

  /** Writes a journal in the legacy backup layout, starting at {@code firstIndex}. */
  private Path legacyJournal(final long firstIndex, final Consumer<SegmentedJournal> entries)
      throws IOException, FlushException {
    final var directory = Files.createTempDirectory(dataDirectory, "legacy-backup-");
    try (final var legacyJournal =
        SegmentedJournal.builder(meterRegistry)
            .withDirectory(directory.toFile())
            .withName(raftPartition.name())
            .withMetaStore(mock(JournalMetaStore.class))
            .build()) {
      legacyJournal.reset(firstIndex);
      entries.accept(legacyJournal);
      legacyJournal.flush();
    }
    return directory;
  }

  /**
   * Takes a snapshot of a partition without exporters that processed every record up to {@code
   * lastWrittenPosition}.
   */
  private PersistedSnapshot takeSnapshot(final long index, final long lastWrittenPosition) {
    return takeSnapshot(index, lastWrittenPosition, Long.MAX_VALUE, lastWrittenPosition);
  }

  private PersistedSnapshot takeSnapshot(
      final long index,
      final long processedPosition,
      final long exportedPosition,
      final long lastWrittenPosition) {
    final var transientSnapshot =
        snapshotStore
            .newTransientSnapshot(index, 1, processedPosition, exportedPosition, false)
            .get();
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

  @Nested
  final class StreamingLayout {

    @Test
    void shouldRestoreFromArchivedSnapshotAndStreamedLog() throws Exception {
      // given
      appendRecords(1, 3);
      appendConfiguration();
      appendRecords(4, 6);
      final var snapshot = takeSnapshot(2, 2);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(1, 4);
      uploadLog(5, 7);
      saveStreamingBackup(1, 5, Optional.of(snapshot.getId()));

      // when
      restoreService.restore(1, BackupValidator.none());

      // then
      assertThat(restoredRecords())
          .describedAs(
              "entries after the snapshot up to the checkpoint, including index 4 without records")
          .containsExactlyElementsOf(sourceRecords(3, 6));
      assertThat(dataDirectoryToRestore.resolve("snapshots"))
          .isDirectoryContaining("glob:**/" + snapshot.getId())
          .isDirectoryContaining("glob:**/" + snapshot.getId() + ".checksum");
    }

    @Test
    void shouldRestoreFromStreamedLogWithoutSnapshot() throws Exception {
      // given
      appendRecords(1, 4);
      uploadLog(1, 4);
      saveStreamingBackup(1, 3, Optional.empty());

      // when
      restoreService.restore(1, BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(1, 3));
    }

    @Test
    void shouldRestoreChainOfStreamingBackupsUpToMarker() throws Exception {
      // given
      appendRecords(1, 4);
      appendConfiguration();
      appendRecords(5, 9);
      uploadLog(1, 7);
      uploadLog(8, 10);
      saveStreamingBackup(1, 4, Optional.empty());
      saveStreamingBackup(2, 9, Optional.empty());

      // when
      restoreService.restore(restoreUpTo(7, 1L, 2L), BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(1, 8));
    }

    @Test
    void shouldRejectManifestIndexThatDisagreesWithSnapshotId() throws Exception {
      // given
      appendRecords(1, 12);
      final var snapshot = takeSnapshot(2, 2);
      final var archived = archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      // the files and their checksum stay valid, only the manifest claims a later index
      objectStore.put(
          LOG_ID.snapshotManifestKey(snapshot.getId()),
          new SnapshotManifest(
                  archived.snapshotId(),
                  10,
                  archived.term(),
                  archived.processedPosition(),
                  archived.minExportedPosition(),
                  archived.maxExportedPosition(),
                  archived.lastFollowupEventPosition(),
                  archived.historyId(),
                  archived.uploadedAt(),
                  archived.files())
              .toJson());
      uploadLog(1, 12);
      saveStreamingBackup(1, 12, Optional.of(snapshot.getId()));

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(snapshot.getId())
          .hasMessageContaining("to be at index 2, but its manifest reports index 10");
    }

    @Test
    void shouldRejectArchivedSnapshotOfAnotherHistory() throws Exception {
      // given
      appendRecords(1, 4);
      final var snapshot = takeSnapshot(2, 2);
      archiveSnapshot(snapshot, Optional.of(UUID.randomUUID()));
      uploadLog(1, 4);
      saveStreamingBackup(1, 4, Optional.of(snapshot.getId()));

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the archived snapshot %s of backup".formatted(snapshot.getId()))
          .hasMessageContaining("to precede checkpoint position 4 on history " + HISTORY_ID);
    }

    @Test
    void shouldRejectStreamingBackupsOfDifferentTenants() throws Exception {
      // given
      appendRecords(1, 8);
      uploadLog(1, 8);
      saveStreamingBackup(1, 4, Optional.empty());
      saveStreamingBackup(2, 8, Optional.empty(), Optional.of(CLUSTER_ID), Optional.of("other"));

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "comes from cluster 'cluster' and tenant 'other' after a backup from cluster 'cluster' and tenant 'tenant'");
    }

    @Test
    void shouldRejectStreamingBackupWithoutClusterId() {
      // given
      saveStreamingBackup(1, 4, Optional.empty(), Optional.empty(), Optional.of(TENANT_ID));

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("to name its source cluster ID, but it has none");
    }

    @Test
    void shouldRejectStreamingBackupWhenStoreHasNoObjectStore() {
      // given
      backupStore.objectStore = null;
      saveStreamingBackup(1, 4, Optional.empty());

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("does not expose an object store")
          .hasMessageContaining("checkpoint=1");
    }
  }

  @Nested
  final class FirstLogPosition {

    @Test
    void shouldKeepLogFromFirstLogPositionBeforeSnapshot() throws Exception {
      // given - an exporter lagging at position 25 when the snapshot at index 49 was taken
      appendRecords(1, 70);
      final var snapshot = takeSnapshot(49, 49, 25, 49);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(1, 20);
      uploadLog(21, 40);
      uploadLog(41, 70);
      saveStreamingBackup(1, 60, Optional.of(snapshot.getId()), OptionalLong.of(25), HISTORY_ID);

      // when
      restoreService.restore(1, BackupValidator.none());

      // then
      assertThat(restoredRecords())
          .describedAs("the records from the segment holding position 25 up to the checkpoint")
          .containsExactlyElementsOf(sourceRecords(21, 60));
    }

    @Test
    void shouldFindRollupHoldingFirstLogPositionPastFirstBackupOfChain() throws Exception {
      // given - rollup [1, 90] replaced every broker object but [51, 60] and [61, 80], whose
      // records all follow the first backup's checkpoint at position 60
      appendRecords(1, 90);
      final var snapshot = takeSnapshot(54, 54, 25, 54);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(51, 60);
      uploadLog(61, 80);
      uploadRollup(1, 90);
      saveStreamingBackup(1, 60, Optional.of(snapshot.getId()), OptionalLong.of(25), HISTORY_ID);
      saveStreamingBackup(2, 85, Optional.empty());

      // when
      restoreService.restore(restoreUpTo(85, 1L, 2L), BackupValidator.none());

      // then
      assertThat(restoredRecords())
          .describedAs("the records from the rollup holding position 25 up to the marker")
          .containsExactlyElementsOf(sourceRecords(1, 85));
    }

    @Test
    void shouldRejectUploadedLogMissingSegmentBeforeSnapshot() throws Exception {
      // given - the segment holding the exporter position 25 is gone from the uploaded log
      appendRecords(1, 70);
      final var snapshot = takeSnapshot(49, 49, 25, 49);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(1, 20);
      uploadLog(41, 70);
      saveStreamingBackup(1, 60, Optional.of(snapshot.getId()), OptionalLong.of(25), HISTORY_ID);

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Failed to find the log of backup")
          .hasMessageContaining(
              "to hold every entry from position 25 through index 50, but entry 40 is missing");
    }

    @Test
    void shouldRejectUploadedLogNotHoldingTheEntryAfterTheSnapshot() throws Exception {
      // given
      appendRecords(1, 70);
      final var snapshot = takeSnapshot(49, 49, 25, 49);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(51, 70);
      saveStreamingBackup(1, 60, Optional.of(snapshot.getId()), OptionalLong.of(25), HISTORY_ID);

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Failed to find the log of backup")
          .hasMessageContaining("to hold index 50, but it is missing");
    }

    @Test
    void shouldRejectStreamedLogNotHoldingFirstLogPosition() throws Exception {
      // given - no snapshot, so the log is restored from index 1, which starts after position 2
      appendRecords(3, 10);
      uploadLog(1, 8);
      saveStreamingBackup(1, 10, Optional.empty(), OptionalLong.of(2), HISTORY_ID);

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected consecutive record positions on partition 1, but entry 1 starts at position 3 after position 0");
    }
  }

  @Nested
  final class SnapshotPositions {

    @Test
    void shouldRejectStreamedLogStartingAfterSnapshotProcessedPosition() throws Exception {
      // given - the snapshot at index 3 processed position 3, but entry 4 starts at position 6
      appendRecords(1, 3);
      appendRecords(6, 10);
      final var snapshot = takeSnapshot(3, 3);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(1, 3);
      uploadLog(4, 8);
      saveStreamingBackup(1, 9, Optional.of(snapshot.getId()));

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the journal restored from backup 1 to hold a record at or before position 4, the position after the snapshot's processed position 3, but its first record is at position 6");
    }

    @Test
    void shouldKeepPrefixBeforeSnapshotProcessedPosition() throws Exception {
      // given - the object holding the entry after the snapshot at index 3 starts at position 2
      appendRecords(1, 10);
      final var snapshot = takeSnapshot(3, 3);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(1, 1);
      uploadLog(2, 10);
      saveStreamingBackup(1, 9, Optional.of(snapshot.getId()), OptionalLong.of(4), HISTORY_ID);

      // when
      restoreService.restore(1, BackupValidator.none());

      // then
      assertThat(restoredRecords())
          .describedAs("the records of the object holding position 4 up to the checkpoint")
          .containsExactlyElementsOf(sourceRecords(2, 9));
    }

    @Test
    void shouldRejectUploadedLogMissingRecordsAfterSnapshotExportedPosition() throws Exception {
      // given - exporters resume after position 4, but the uploaded log, like the backup's first
      // log position, starts at position 6
      appendRecords(1, 20);
      final var snapshot = takeSnapshot(10, 10, 4, 10);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(6, 20);
      saveStreamingBackup(1, 15, Optional.of(snapshot.getId()), OptionalLong.of(6), HISTORY_ID);

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Failed to find the log of backup %s from position 5, the position after the snapshot's lowest exported position 4"
                  .formatted(new BackupIdentifierImpl(nodeId, partitionId, 1)))
          .hasMessageContaining(
              "to hold every entry from position 5 through index 11, but entry 5 is missing");
    }

    @Test
    void shouldKeepLogFromSnapshotExportedPositionBeforeFirstLogPosition() throws Exception {
      // given - exporters resume after position 4, before the backup's first log position 8
      appendRecords(1, 20);
      final var snapshot = takeSnapshot(10, 10, 4, 10);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(1, 4);
      uploadLog(5, 7);
      uploadLog(8, 20);
      saveStreamingBackup(1, 15, Optional.of(snapshot.getId()), OptionalLong.of(8), HISTORY_ID);

      // when
      restoreService.restore(1, BackupValidator.none());

      // then
      assertThat(restoredRecords())
          .describedAs("the records from the object holding position 5 up to the checkpoint")
          .containsExactlyElementsOf(sourceRecords(5, 15));
    }

    @Test
    void shouldStreamFromSnapshotWhoseExportedPositionWasUnknown() throws Exception {
      // given - exported position 0, as recorded before any exporter position was known
      appendRecords(1, 10);
      final var snapshot = takeSnapshot(3, 3, 0, 3);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(4, 10);
      saveStreamingBackup(1, 9, Optional.of(snapshot.getId()));

      // when
      restoreService.restore(1, BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(4, 9));
    }
  }

  @Nested
  final class ArchivedSnapshotMetadata {

    @Test
    void shouldRejectManifestUnderstatingSnapshotPositions() throws Exception {
      // given - the snapshot processed position 10, but its manifest claims position 1
      appendRecords(1, 12);
      final var snapshot = takeSnapshot(2, 10, 1, 10);
      final var archived = archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      objectStore.put(
          LOG_ID.snapshotManifestKey(snapshot.getId()),
          new SnapshotManifest(
                  archived.snapshotId(),
                  archived.index(),
                  archived.term(),
                  1,
                  1,
                  1,
                  1,
                  archived.historyId(),
                  archived.uploadedAt(),
                  archived.files())
              .toJson());
      uploadLog(1, 12);
      saveStreamingBackup(1, 5, Optional.of(snapshot.getId()));

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "to have the positions its manifest names, but the snapshot has processed position 10");
    }
  }

  @Nested
  final class Lineage {

    @Test
    void shouldRejectBackupOfForkReplacingRestoredEntries() throws Exception {
      // given - backup 1 restores history H through index 4, but backup 2's fork F starts at 3
      appendRecords(1, 8);
      uploadLog(1, 4);
      uploadLog(FORK_ID, 3, 8);
      putFork(FORK_ID, HISTORY_ID, 2, 2);
      saveStreamingBackup(1, 4, Optional.empty());
      saveStreamingBackup(2, 8, Optional.empty(), OptionalLong.empty(), FORK_ID);

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected backup %s of history %s to continue the journal restored through index 4 from history %s"
                  .formatted(new BackupIdentifierImpl(nodeId, partitionId, 2), FORK_ID, HISTORY_ID))
          .hasMessageContaining("replaces entries of the restored lineage");
    }

    @Test
    void shouldContinueWithBackupOfForkAfterRestoredEntries() throws Exception {
      // given
      appendRecords(1, 8);
      uploadLog(1, 4);
      uploadLog(FORK_ID, 5, 8);
      putFork(FORK_ID, HISTORY_ID, 4, 4);
      saveStreamingBackup(1, 4, Optional.empty());
      saveStreamingBackup(2, 8, Optional.empty(), OptionalLong.empty(), FORK_ID);

      // when
      restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(1, 8));
    }
  }

  @Nested
  final class ConsecutiveStreamingBackups {

    @Test
    void shouldReadSegmentSharedByConsecutiveBackupsOnce() throws Exception {
      // given
      final var opened = new CopyOnWriteArrayList<String>();
      backupStore.objectStore =
          new ForwardingObjectStore(objectStore) {
            @Override
            public Optional<InputStream> openRange(
                final String key, final long offset, final long length) {
              opened.add(key);
              return super.openRange(key, offset, length);
            }
          };
      appendRecords(1, 12);
      uploadLog(1, 12);
      saveStreamingBackup(1, 4, Optional.empty());
      saveStreamingBackup(2, 8, Optional.empty());
      saveStreamingBackup(3, 12, Optional.empty());

      // when
      restoreService.restore(restoreUpTo(12, 1L, 2L, 3L), BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(1, 12));
      assertThat(opened).hasSize(1);
    }

    @Test
    void shouldRejectCheckpointOfEarlierBackupInsideBatch() throws Exception {
      // given
      appendRecords(1, 3);
      appendBatch(4, 2);
      appendRecords(6, 8);
      uploadLog(1, 7);
      saveStreamingBackup(1, 4, Optional.empty());
      saveStreamingBackup(2, 8, Optional.empty());

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the checkpoint record at position 4 to end an entry, but entry 4 holds positions 4 to 5");
    }

    @Test
    void shouldRestoreFromTheLastStreamingBackupUpToAMarkerAfterIt() throws Exception {
      // given
      appendRecords(1, 10);
      uploadLog(1, 10);
      saveStreamingBackup(1, 4, Optional.empty());
      saveStreamingBackup(2, 6, Optional.empty());

      // when
      restoreService.restore(restoreUpTo(9, 1L, 2L), BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(1, 9));
    }

    @Test
    void shouldRejectMarkerAfterTheLastStreamingBackupWhoseRecordIsNoCheckpoint() throws Exception {
      // given - the record at the marker's position is not a checkpoint record
      appendRecords(1, 8);
      appendRecord(9, ValueType.PROCESS_INSTANCE);
      appendRecords(10, 10);
      uploadLog(1, 10);
      saveStreamingBackup(1, 4, Optional.empty());
      saveStreamingBackup(2, 6, Optional.empty());

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(9, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Expected the restored record at position 9 to be the checkpoint record of the marker restored to, but it is a PROCESS_INSTANCE record");
    }

    @Test
    void shouldRejectCheckpointOfTheLastBackupInsideBatchWhenRestoringPastIt() throws Exception {
      // given - backup 1's checkpoint record shares its entry with the next record
      appendRecords(1, 3);
      appendBatch(4, 2);
      appendRecords(6, 8);
      uploadLog(1, 7);
      saveStreamingBackup(1, 4, Optional.empty());

      // when - then
      assertThatThrownBy(() -> restoreService.restore(restoreUpTo(7, 1L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the checkpoint record at position 4 to end an entry, but entry 4 holds positions 4 to 5");
    }

    @Test
    void shouldRejectSkippedCheckpointOfTheLastBackupWhenRestoringPastIt() throws Exception {
      // given - the log starts after backup 1's checkpoint
      appendRecords(5, 9);
      uploadLog(1, 5);
      saveStreamingBackup(1, 4, Optional.empty());

      // when - then
      assertThatThrownBy(() -> restoreService.restore(restoreUpTo(8, 1L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected consecutive record positions on partition 1, but entry 1 starts at position 5 after position 0");
    }

    @Test
    void shouldRejectSkippedCheckpointOfEarlierBackup() throws Exception {
      // given - after the snapshot at index 3, the log skips backup 1's checkpoint at position 4
      appendRecords(1, 3);
      appendRecords(6, 10);
      final var snapshot = takeSnapshot(3, 3);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(1, 3);
      uploadLog(4, 8);
      saveStreamingBackup(1, 4, Optional.of(snapshot.getId()));
      saveStreamingBackup(2, 9, Optional.empty());

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(9, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the streamed log to hold the checkpoint record at position 4, but entry 4 starts at position 6");
    }
  }

  @Nested
  final class MixedLayouts {

    @Test
    void shouldContinueLegacyBackupWithStreamingBackup() throws Exception {
      // given
      appendRecords(1, 4);
      takeSnapshot(2, 3);
      takeBackup(1, 4);
      appendConfiguration();
      appendRecords(5, 8);
      uploadLog(1, 9);
      saveStreamingBackup(2, 8, Optional.empty());

      // when
      restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(1, 9));
    }

    @Test
    void shouldContinueStreamingBackupWithLegacyBackup() throws Exception {
      // given
      appendRecords(1, 4);
      final var snapshot = takeSnapshot(2, 3);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(1, 4);
      saveStreamingBackup(1, 4, Optional.of(snapshot.getId()));
      appendConfiguration();
      appendRecords(5, 8);
      takeBackup(2, 8);

      // when
      restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(3, 9));
    }

    @Test
    void shouldRejectStreamingBackupOfForkReplacingLegacyEntries() throws Exception {
      // given - backup 1's journal holds a configuration entry at index 3, but history F of
      // backup 2 forked at index 2 and holds a record there; both end index 5 at position 4
      saveLegacyBackup(
          1,
          4,
          legacyJournal(
              1,
              journal -> {
                appendRecords(journal, 1, 2);
                appendConfiguration(journal);
                appendRecords(journal, 3, 4);
              }));
      appendRecords(1, 3);
      appendConfiguration();
      appendRecords(4, 8);
      putRootHistory(HISTORY_ID);
      uploadLog(FORK_ID, 3, 9);
      putFork(FORK_ID, HISTORY_ID, 2, 2);
      saveStreamingBackup(2, 8, Optional.empty(), OptionalLong.empty(), FORK_ID);

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "to continue the journal restored from legacy backups, but its lineage forks at index 2 and its entry 3 differs");
    }

    @Test
    void shouldRejectStreamingBackupOfForkBeforeLegacySnapshot() throws Exception {
      // given - history F of backup 2 forked at index 2, but backup 1's journal starts at index 5
      // after its snapshot at index 4, whose state of entries 3 and 4 cannot be checked against F
      appendRecords(1, 3);
      appendConfiguration();
      appendRecords(4, 8);
      final var snapshot = takeSnapshot(4, 3);
      saveLegacyBackup(1, 5, snapshot, legacyJournal(5, journal -> appendRecords(journal, 4, 5)));
      putRootHistory(HISTORY_ID);
      uploadLog(FORK_ID, 3, 9);
      putFork(FORK_ID, HISTORY_ID, 2, 2);
      saveStreamingBackup(2, 8, Optional.empty(), OptionalLong.empty(), FORK_ID);

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "its lineage forks at index 2 and the restored journal starts at index 5 after the snapshot, so the entries [3, 4]");
    }

    @Test
    void shouldContinueLegacyBackupWithStreamingBackupOfForkHoldingItsEntries() throws Exception {
      // given - backup 1 was taken on history F, which forked at index 2
      appendRecords(1, 3);
      appendConfiguration();
      appendRecords(4, 8);
      saveLegacyBackup(
          1,
          4,
          legacyJournal(
              1,
              journal -> {
                appendRecords(journal, 1, 3);
                appendConfiguration(journal);
                appendRecords(journal, 4, 4);
              }));
      putRootHistory(HISTORY_ID);
      uploadLog(FORK_ID, 3, 9);
      putFork(FORK_ID, HISTORY_ID, 2, 2);
      saveStreamingBackup(2, 8, Optional.empty(), OptionalLong.empty(), FORK_ID);

      // when
      restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(1, 9));
    }

    @Test
    void shouldContinueLegacyBackupTakenOnForkAfterStreamedEntries() throws Exception {
      // given - backup 2 was taken on history F after it forked from H at index 6
      appendRecords(1, 12);
      uploadLog(1, 6);
      uploadLog(FORK_ID, 7, 12);
      putFork(FORK_ID, HISTORY_ID, 6, 6);
      saveStreamingBackup(1, 4, Optional.empty());
      saveLegacyBackup(2, 8, legacyJournal(1, journal -> appendRecords(journal, 1, 8)));
      saveStreamingBackup(3, 12, Optional.empty(), OptionalLong.empty(), FORK_ID);

      // when
      restoreService.restore(restoreUpTo(12, 1L, 2L, 3L), BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(1, 12));
    }

    @Test
    void shouldRejectStreamedLogNotContinuingPreviousCheckpoint() throws Exception {
      // given - backup 2's log holds the same indices, but other records
      saveLegacyBackup(1, 4, legacyJournal(1, journal -> appendRecords(journal, 1, 4)));
      appendRecords(6, 13);
      uploadLog(1, 8);
      saveStreamingBackup(2, 13, Optional.empty());

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(13, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the streamed log to continue at position 5 after the previous backup, but entry 5 starts at position 10");
    }
  }

  /** A marker after a legacy backup is restored from the log uploaded after the backup. */
  @Nested
  final class MarkerAfterLegacyBackup {

    private static final UUID UPLOADED_HISTORY_ID =
        DeterministicHistorySupplier.historyId(CLUSTER_ID, TENANT_ID);

    @Test
    void shouldContinueLegacyBackupWithTheLogUploadedAfterItUpToAMarker() throws Exception {
      // given - the backup's files hold records past its checkpoint that differ from the log
      saveLegacyBackup(
          1,
          4,
          legacyJournal(
              1,
              legacy -> {
                appendRecords(legacy, 1, 4);
                appendDivergingRecords(legacy, 5, 8);
              }));
      appendRecords(1, 8);
      storeBackupMetadata(Optional.of(CLUSTER_ID));
      uploadLog(UPLOADED_HISTORY_ID, 1, 8);

      // when
      restoreService.restore(restoreUpTo(7, 1L), BackupValidator.none());

      // then
      assertThat(restoredRecords()).containsExactlyElementsOf(sourceRecords(1, 7));
    }

    @Test
    void shouldRejectMarkerAfterLegacyBackupWhoseRecordIsNoCheckpoint() throws Exception {
      // given - the record at the marker's position is not a checkpoint record
      saveLegacyBackup(1, 4, legacyJournal(1, legacy -> appendRecords(legacy, 1, 4)));
      appendRecords(1, 6);
      appendRecord(7, ValueType.PROCESS_INSTANCE);
      appendRecords(8, 8);
      storeBackupMetadata(Optional.of(CLUSTER_ID));
      uploadLog(UPLOADED_HISTORY_ID, 1, 8);

      // when - then
      assertThatThrownBy(() -> restoreService.restore(restoreUpTo(7, 1L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Expected the restored record at position 7 to be the checkpoint record of the marker restored to, but it is a PROCESS_INSTANCE record");
    }

    @Test
    void shouldRejectMarkerAfterLegacyBackupWithoutTheUploadedLogContinuingIt() throws Exception {
      // given - the uploaded log misses the entry right after the backup's checkpoint
      saveLegacyBackup(1, 4, legacyJournal(1, legacy -> appendRecords(legacy, 1, 8)));
      appendRecords(1, 8);
      storeBackupMetadata(Optional.of(CLUSTER_ID));
      uploadLog(UPLOADED_HISTORY_ID, 6, 8);

      // when - then - the backup's own records past its checkpoint do not stand in for it
      assertThatThrownBy(() -> restoreService.restore(restoreUpTo(7, 1L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Failed to restore the log of backup")
          .hasMessageContaining("from index 5 up to position 7");
    }

    @Test
    void shouldRejectMarkerAfterLegacyBackupWhenTheBackupMetadataNamesNoCluster() throws Exception {
      // given
      saveLegacyBackup(1, 4, legacyJournal(1, legacy -> appendRecords(legacy, 1, 8)));
      appendRecords(1, 8);
      storeBackupMetadata(Optional.empty());
      uploadLog(UPLOADED_HISTORY_ID, 1, 8);

      // when - then
      assertThatThrownBy(() -> restoreService.restore(restoreUpTo(7, 1L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the backup metadata of partition 1 to name the cluster and tenant of the log uploaded after backup");
    }

    @Test
    void shouldRejectMarkerAfterLegacyBackupWhoseCheckpointRecordIsBatchedWithLaterRecords()
        throws Exception {
      // given - the backup's checkpoint record at position 4 shares entry 4 with position 5
      final Consumer<SegmentedJournal> log =
          journal -> {
            appendRecords(journal, 1, 3);
            appendBatch(journal, 4, 2);
            appendRecords(journal, 6, 8);
          };
      saveLegacyBackup(1, 4, legacyJournal(1, log));
      log.accept(journal);
      storeBackupMetadata(Optional.of(CLUSTER_ID));
      uploadLog(UPLOADED_HISTORY_ID, 1, 7);

      // when - then - continuing after entry 4 would restore position 5 from the backup's files
      assertThatThrownBy(() -> restoreService.restore(restoreUpTo(7, 1L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage(
              "Expected the journal restored from legacy backup 1 to end with its checkpoint record at position 4 to continue with the log uploaded after it, but its last entry 4 holds positions 4 to 5");
    }

    /** Appends records at the given positions whose content belongs to other positions. */
    private static void appendDivergingRecords(
        final SegmentedJournal journal, final long fromPosition, final long toPosition) {
      for (long position = fromPosition; position <= toPosition; position++) {
        journal.append(
            position,
            new DirectBufferWriter(
                new UnsafeBuffer(TestRaftEntries.applicationEntry(position + 1_000, 1))));
      }
    }
  }

  @Nested
  final class RestoredJournalConsistency {

    @Test
    void shouldRejectLegacyJournalStartingAfterSnapshot() throws Exception {
      // given
      final var snapshot = takeSnapshot(5, 4);
      saveLegacyBackup(1, 10, snapshot, legacyJournal(8, journal -> appendRecords(journal, 8, 10)));

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the journal restored from backup 1 to start at or before index 6 to continue snapshot index 5, but it starts at index 8");
    }

    @Test
    void shouldRejectLegacyJournalWithoutSnapshotStartingAfterFirstIndex() throws Exception {
      // given
      saveLegacyBackup(1, 5, legacyJournal(3, journal -> appendRecords(journal, 3, 5)));

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the journal restored from backup 1 to start at or before index 1 to continue snapshot index 0, but it starts at index 3");
    }

    @Test
    void shouldRejectStreamedLogStartingAfterSnapshot() throws Exception {
      // given
      appendRecords(1, 8);
      final var snapshot = takeSnapshot(2, 2);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      uploadLog(5, 8);
      saveStreamingBackup(1, 8, Optional.of(snapshot.getId()));

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Failed to restore the log of backup")
          .hasMessageContaining("from index 3 up to position 8")
          .hasMessageContaining("Missing entry 3");
    }

    @Test
    void shouldRejectStreamedLogWithoutSnapshotStartingAfterFirstIndex() throws Exception {
      // given
      appendRecords(1, 8);
      uploadLog(3, 8);
      saveStreamingBackup(1, 8, Optional.empty());

      // when - then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("from index 1 up to position 8")
          .hasMessageContaining("Missing entry 1");
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2})
    void shouldRejectStreamedRestorePositionFollowedByRecordsOfItsBatch(final long position)
        throws Exception {
      // given
      appendBatch(1, 3);
      appendRecords(4, 5);
      uploadLog(1, 3);
      saveStreamingBackup(1, 5, Optional.empty());

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(position, 1L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected a record at position %d on partition 1 to end an entry, but entry 1 holds positions 1 to 3"
                  .formatted(position));
    }
  }

  @Nested
  final class AdjacentBackups {

    @Test
    void shouldRestoreBackupWhoseLogStartsRightAfterPreviousCheckpoint() throws Exception {
      // given
      saveLegacyBackup(1, 4, legacyJournal(1, journal -> appendRecords(journal, 1, 4)));
      saveLegacyBackup(2, 8, legacyJournal(5, journal -> appendRecords(journal, 5, 8)));

      // when
      restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none());

      // then
      assertThat(restoredRecords())
          .extracting(RestoredRecord::index, RestoredRecord::asqn)
          .containsExactly(
              tuple(1L, 1L),
              tuple(2L, 2L),
              tuple(3L, 3L),
              tuple(4L, 4L),
              tuple(5L, 5L),
              tuple(6L, 6L),
              tuple(7L, 7L),
              tuple(8L, 8L));
    }

    @Test
    void shouldKeepLeadingEntriesWithoutRecordsOfAdjacentBackup() throws Exception {
      // given
      saveLegacyBackup(1, 4, legacyJournal(1, journal -> appendRecords(journal, 1, 4)));
      saveLegacyBackup(
          2,
          6,
          legacyJournal(
              5,
              journal -> {
                appendConfiguration(journal);
                appendRecords(journal, 5, 6);
              }));

      // when
      restoreService.restore(restoreUpTo(6, 1L, 2L), BackupValidator.none());

      // then
      assertThat(restoredRecords())
          .extracting(RestoredRecord::index, RestoredRecord::asqn)
          .endsWith(
              tuple(4L, 4L), tuple(5L, SegmentedJournal.ASQN_IGNORE), tuple(6L, 5L), tuple(7L, 6L));
    }

    @Test
    void shouldRejectAdjacentBackupMissingEntryWithoutRecords() throws Exception {
      // given - index 5 held a configuration entry, which neither backup contains
      saveLegacyBackup(1, 4, legacyJournal(1, journal -> appendRecords(journal, 1, 4)));
      saveLegacyBackup(2, 6, legacyJournal(6, journal -> appendRecords(journal, 5, 6)));

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(6, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining(
              "Expected the log after checkpoint position 4 to continue at index 5, but it continues at index 6");
    }

    @Test
    void shouldRejectBackupWhoseLogStartsAfterPositionRightAfterPreviousCheckpoint()
        throws Exception {
      // given
      saveLegacyBackup(1, 4, legacyJournal(1, journal -> appendRecords(journal, 1, 4)));
      saveLegacyBackup(2, 8, legacyJournal(5, journal -> appendRecords(journal, 6, 8)));

      // when - then
      assertThatThrownBy(
              () -> restoreService.restore(restoreUpTo(8, 1L, 2L), BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("Cannot find a record at checkpoint position 4");
    }
  }

  @Nested
  final class ForwardCompatibility {

    @Test
    void shouldRestoreStreamingBackupWithForwardCompatibleExtensionsAndUnrecognizedStoreKeys()
        throws Exception {
      // given - root + fork history manifests, snapshot manifest with additive JSON fields,
      // segments with optional metadata (both inside and exceeding tail guess) and unknown level,
      // alongside unrecognized object-store keys
      appendRecords(1, 3);
      appendConfiguration();
      appendRecords(4, 9);
      final var snapshot = takeSnapshot(2, 2, 1, 2);
      final var archivedManifest = archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      objectStore.put(
          LOG_ID.snapshotManifestKey(snapshot.getId()),
          withUnknownFields(
              archivedManifest.toJson(),
              root -> {
                root.put("futureSnapshotVersion", 2);
                root.putObject("futureSnapshotMetadata").put("tier", "warm");
                for (final var fileNode : root.withArray("files")) {
                  if (fileNode instanceof final ObjectNode fileObject) {
                    fileObject.put("sha256", "deadbeef");
                    fileObject.put("futureFileFlag", true);
                  }
                }
              }));

      objectStore.put(
          LOG_ID.historyManifestKey(HISTORY_ID),
          withUnknownFields(
              HistoryManifest.root(HISTORY_ID, partitionId, ROOT_HISTORY_CREATED_AT).toJson(),
              root -> {
                root.put("futureRootField", "v2");
                root.putObject("futureRetentionHint").put("days", 30);
              }));
      objectStore.put(
          LOG_ID.historyManifestKey(FORK_ID),
          withUnknownFields(
              HistoryManifest.fork(
                      FORK_ID,
                      partitionId,
                      HISTORY_ID,
                      5,
                      4,
                      ROOT_HISTORY_CREATED_AT.plusSeconds(1))
                  .toJson(),
              root -> root.put("futureForkReason", "failover")));

      final var largeUnknownMetadata = new byte[20 * 1024];
      Arrays.fill(largeUnknownMetadata, (byte) 0x5A);
      objectStore.put(
          BackupSegmentKey.random(LOG_ID, HISTORY_ID, 5).key(),
          segmentBytes(
              HISTORY_ID,
              1,
              5,
              BackupSegmentWriter.Options.DEFAULT
                  .withLevel(BackupSegmentLevel.of(2))
                  .withExtraMetadata(Map.of(900, new byte[] {1, 2, 3}, 0xFFFF, new byte[0]))));
      objectStore.put(
          BackupSegmentKey.random(LOG_ID, FORK_ID, 10).key(),
          segmentBytes(
              FORK_ID,
              6,
              10,
              BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(
                  Map.of(0x9000, largeUnknownMetadata))));

      final var unrecognizedObjects =
          Map.of(
              LOG_ID.segmentsPrefix(HISTORY_ID) + "00000000000000000005-000000000000.v2",
              "unrecognized-segment-v2".getBytes(StandardCharsets.UTF_8),
              LOG_ID.segmentsPrefix(FORK_ID) + "future-segment-index.idx",
              new byte[] {(byte) 0xFF, 0x00, 0x42},
              LOG_ID.snapshotManifestsPrefix() + "future-manifest.v2",
              "not-json-manifest".getBytes(StandardCharsets.UTF_8),
              LOG_ID.snapshotPrefix(snapshot.getId()) + "future-sidecar.bin",
              "unrecognized-snapshot-sidecar".getBytes(StandardCharsets.UTF_8),
              LogId.historiesPrefix(CLUSTER_ID, TENANT_ID) + "future-catalog.bin",
              "unrecognized-history-catalog".getBytes(StandardCharsets.UTF_8),
              CLUSTER_ID + "/" + TENANT_ID + "/" + partitionId + "/future-layer/state.bin",
              "unrecognized-partition-object".getBytes(StandardCharsets.UTF_8),
              "unrecognized-root-artifact.bin",
              "unrecognized-root-data".getBytes(StandardCharsets.UTF_8));
      unrecognizedObjects.forEach(objectStore::put);

      saveStreamingBackup(1, 8, Optional.of(snapshot.getId()), OptionalLong.of(2), FORK_ID);

      // when
      restoreService.restore(1, BackupValidator.none());

      // then
      assertThat(restoredRecords())
          .describedAs("all journal entries from the rewind segment through the checkpoint")
          .containsExactlyElementsOf(sourceRecords(1, 9));

      final var snapshotsDirectory = dataDirectoryToRestore.resolve("snapshots");
      assertThat(snapshotsDirectory.toFile())
          .exists()
          .isDirectoryContaining("regex:.*/" + snapshot.getId())
          .isDirectoryContaining("regex:.*/" + snapshot.getId() + ".checksum");
      final var restoredSnapshotDir = snapshotsDirectory.resolve(snapshot.getId());
      assertThat(getRegularFiles(restoredSnapshotDir))
          .containsExactlyInAnyOrderElementsOf(getRegularFiles(snapshot.getPath()));
      assertThat(restoredSnapshotDir.resolve(SNAPSHOT_FILE_NAME))
          .hasSameBinaryContentAs(snapshot.getPath().resolve(SNAPSHOT_FILE_NAME));

      final var lastRestoredRecord = restoredRecords().getLast();
      assertThat(storedConfiguration())
          .isNotNull()
          .satisfies(
              configuration -> {
                assertThat(configuration.index()).isEqualTo(lastRestoredRecord.index());
                assertThat(configuration.term()).isEqualTo(1L);
                assertThat(configuration.force()).isFalse();
                assertThat(configuration.oldMembers()).isEmpty();
                assertThat(configuration.newMembers())
                    .extracting(member -> member.memberId().id(), RaftMember::getType)
                    .containsExactlyInAnyOrder(
                        tuple("0", Type.ACTIVE), tuple("1", Type.ACTIVE), tuple("2", Type.ACTIVE));
              });
      assertThat(unrecognizedObjects)
          .allSatisfy(
              (key, expected) -> assertThat(objectStore.get(key)).get().isEqualTo(expected));
    }

    @Test
    void shouldFailExplicitlyWithoutPayloadLeakageWhenRequiredSegmentHasUnsupportedFormatVersion()
        throws Exception {
      // given - [1, 4] is valid v1 while required [5, 8] has an unsupported future format version
      // with no usable alternative
      appendRecords(1, 8);
      putRootHistory(HISTORY_ID);
      objectStore.put(
          BackupSegmentKey.random(LOG_ID, HISTORY_ID, 4).key(),
          segmentBytes(HISTORY_ID, 1, 4, BackupSegmentWriter.Options.DEFAULT));
      final var secret = "secret-format-v2-payload-do-not-leak";
      final var unsupportedKey = BackupSegmentKey.random(LOG_ID, HISTORY_ID, 8).key();
      final var validSegment = segmentBytes(HISTORY_ID, 5, 8, BackupSegmentWriter.Options.DEFAULT);
      objectStore.put(
          unsupportedKey,
          TestBackupLog.withUnsupportedFormatVersion(
              validSegment, secret.getBytes(StandardCharsets.UTF_8)));
      saveStreamingBackup(1, 8, Optional.empty());

      // when / then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("checkpoint=1")
          .hasMessageContaining(unsupportedKey)
          .hasMessageContaining("Unsupported .seg format version 2")
          .hasRootCauseInstanceOf(BackupSegmentException.UnsupportedVersion.class)
          .satisfies(
              error -> {
                assertNoMessageInChainContains(error, secret);
                final var rootCause = findUnsupportedVersion(error);
                assertThat(rootCause.scope())
                    .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.FORMAT);
                assertThat(rootCause.foundVersion()).isEqualTo(2);
                assertThat(rootCause.supportedVersion())
                    .isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
              });
      assertThat(dataDirectoryToRestore.resolve(raftPartition.name() + ".meta")).doesNotExist();
      assertThat(dataDirectoryToRestore.resolve(raftPartition.name() + ".conf")).doesNotExist();
    }

    @Test
    void shouldFailExplicitlyWithoutPayloadLeakageWhenRequiredSegmentHasUnsupportedBodyVersion()
        throws Exception {
      // given - [1, 4] is valid v1 while required [5, 8] has a valid v1 tail with body version 2
      // and no usable alternative
      appendRecords(1, 8);
      putRootHistory(HISTORY_ID);
      objectStore.put(
          BackupSegmentKey.random(LOG_ID, HISTORY_ID, 4).key(),
          segmentBytes(HISTORY_ID, 1, 4, BackupSegmentWriter.Options.DEFAULT));
      final var secret = "secret-body-v2-payload-do-not-leak";
      final var unsupportedKey = BackupSegmentKey.random(LOG_ID, HISTORY_ID, 8).key();
      final var validSegment = segmentBytes(HISTORY_ID, 5, 8, BackupSegmentWriter.Options.DEFAULT);
      final var futureBodySegment =
          TestBackupLog.withUnsupportedBodyVersion(
              validSegment, secret.getBytes(StandardCharsets.UTF_8));
      // Sanity check the fixture itself has a valid v1 tail before passing it to restore
      final var opened =
          BackupSegment.open(
              futureBodySegment.length,
              (offset, length) ->
                  Arrays.copyOfRange(futureBodySegment, (int) offset, (int) (offset + length)));
      assertThat(opened.footer().bodyFormatVersion()).isEqualTo(2);

      objectStore.put(unsupportedKey, futureBodySegment);
      saveStreamingBackup(1, 8, Optional.empty());

      // when / then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("checkpoint=1")
          .hasMessageContaining(unsupportedKey)
          .hasRootCauseInstanceOf(BackupSegmentException.UnsupportedVersion.class)
          .satisfies(
              error -> {
                assertNoMessageInChainContains(error, secret);
                final var rootCause = findUnsupportedVersion(error);
                assertThat(rootCause.scope())
                    .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.BODY);
                assertThat(rootCause.foundVersion()).isEqualTo(2);
                assertThat(rootCause.supportedVersion())
                    .isEqualTo(BackupSegmentFooter.BODY_FORMAT_VERSION);
              });
      assertThat(dataDirectoryToRestore.resolve(raftPartition.name() + ".meta")).doesNotExist();
      assertThat(dataDirectoryToRestore.resolve(raftPartition.name() + ".conf")).doesNotExist();
    }

    @Test
    void shouldFailExplicitlyWhenRewindSegmentBeforeSnapshotHasUnsupportedFormatVersion()
        throws Exception {
      // given - snapshot at index 4 has minExportedPosition = 2, so restore must walk back into
      // [1, 4], whose only segment has an unsupported format version
      appendRecords(1, 8);
      final var snapshot = takeSnapshot(4, 4, 2, 4);
      archiveSnapshot(snapshot, Optional.of(HISTORY_ID));
      putRootHistory(HISTORY_ID);
      final var secret = "secret-rewind-v2-payload-do-not-leak";
      final var unsupportedKey = BackupSegmentKey.random(LOG_ID, HISTORY_ID, 4).key();
      final var validRewind = segmentBytes(HISTORY_ID, 1, 4, BackupSegmentWriter.Options.DEFAULT);
      objectStore.put(
          unsupportedKey,
          TestBackupLog.withUnsupportedFormatVersion(
              validRewind, secret.getBytes(StandardCharsets.UTF_8)));
      objectStore.put(
          BackupSegmentKey.random(LOG_ID, HISTORY_ID, 8).key(),
          segmentBytes(HISTORY_ID, 5, 8, BackupSegmentWriter.Options.DEFAULT));
      saveStreamingBackup(1, 8, Optional.of(snapshot.getId()));

      // when / then
      assertThatThrownBy(() -> restoreService.restore(1, BackupValidator.none()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("checkpoint=1")
          .hasMessageContaining(unsupportedKey)
          .hasMessageContaining("Unsupported .seg format version 2")
          .hasRootCauseInstanceOf(BackupSegmentException.UnsupportedVersion.class)
          .satisfies(
              error -> {
                assertNoMessageInChainContains(error, secret);
                final var rootCause = findUnsupportedVersion(error);
                assertThat(rootCause.scope())
                    .isEqualTo(BackupSegmentException.UnsupportedVersion.Scope.FORMAT);
                assertThat(rootCause.foundVersion()).isEqualTo(2);
                assertThat(rootCause.supportedVersion())
                    .isEqualTo(BackupSegmentFooter.FORMAT_VERSION);
              });
      assertThat(dataDirectoryToRestore.resolve(raftPartition.name() + ".meta")).doesNotExist();
      assertThat(dataDirectoryToRestore.resolve(raftPartition.name() + ".conf")).doesNotExist();
    }

    private static byte[] withUnknownFields(
        final byte[] json, final Consumer<ObjectNode> customizer) throws IOException {
      final var tree = (ObjectNode) BackupMetadataSyncer.MAPPER.readTree(json);
      customizer.accept(tree);
      return BackupMetadataSyncer.MAPPER.writeValueAsBytes(tree);
    }

    private static void assertNoMessageInChainContains(final Throwable error, final String secret) {
      Throwable current = error;
      for (int depth = 0; current != null && depth < 32; depth++) {
        assertThat(current.getMessage()).doesNotContain(secret);
        current = current.getCause();
      }
    }

    private static BackupSegmentException.UnsupportedVersion findUnsupportedVersion(
        final Throwable error) {
      Throwable current = error;
      for (int depth = 0; current != null && depth < 32; depth++) {
        if (current instanceof final BackupSegmentException.UnsupportedVersion unsupported) {
          return unsupported;
        }
        current = current.getCause();
      }
      throw new AssertionError("Expected UnsupportedVersion in cause chain", error);
    }
  }

  private record RestoredRecord(long index, long asqn, String data) {}
}
