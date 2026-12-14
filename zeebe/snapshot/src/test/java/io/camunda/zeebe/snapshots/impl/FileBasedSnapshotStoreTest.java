/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.snapshots.impl;

import static java.nio.file.StandardOpenOption.CREATE_NEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;

import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerRule;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotListener;
import io.camunda.zeebe.snapshots.SnapshotCopyUtil;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotNotFoundException;
import io.camunda.zeebe.snapshots.SnapshotFileInfoProvider;
import io.camunda.zeebe.snapshots.SnapshotFilesInfo;
import io.camunda.zeebe.snapshots.TestSnapshotFileInfoProvider;
import io.camunda.zeebe.snapshots.TransientSnapshot;
import io.camunda.zeebe.test.util.asserts.DirectoryAssert;
import io.camunda.zeebe.util.FileUtil;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.CRC32C;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.rules.TemporaryFolder;

public class FileBasedSnapshotStoreTest {
  private static final String SNAPSHOT_DIRECTORY = "snapshots";

  private static final String SNAPSHOT_CONTENT_FILE_NAME = "file1.txt";
  private static final String SNAPSHOT_CONTENT = "this is the content";
  private static final Integer PARTITION_ID = 1;

  @Rule public TemporaryFolder temporaryFolder = new TemporaryFolder();
  @Rule public ActorSchedulerRule scheduler = new ActorSchedulerRule();

  private Path snapshotsDir;
  private FileBasedSnapshotStore snapshotStore;
  private Path rootDirectory;
  private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

  @Before
  public void before() throws IOException {
    rootDirectory = temporaryFolder.newFolder("snapshots").toPath();
    snapshotsDir = rootDirectory.resolve(SNAPSHOT_DIRECTORY);
    snapshotStore = createStore(rootDirectory);
  }

  @AfterEach
  public void after() {
    meterRegistry.clear();
    meterRegistry.close();
  }

  @Test
  public void shouldCreateDirectoriesIfNotExist() {
    // given
    final var root = temporaryFolder.getRoot().toPath();

    // when
    final var store =
        new FileBasedSnapshotStore(
            0, 1, root, snapshotPath -> SnapshotFilesInfo.none(), meterRegistry);

    // then
    assertThat(root.resolve(FileBasedSnapshotStoreImpl.SNAPSHOTS_DIRECTORY)).exists().isDirectory();
    assertThat(root.resolve(FileBasedSnapshotStoreImpl.SNAPSHOTS_BOOTSTRAP_DIRECTORY))
        .exists()
        .isDirectory();
    assertThat(store.getLatestSnapshot()).isEmpty();
  }

  @Test
  public void shouldDeleteStore() {
    // given

    // when
    snapshotStore.delete().join();

    // then
    assertThat(snapshotsDir).doesNotExist();
  }

  @Test
  public void shouldContinueRunningWhenCpuBudgetIsExhausted() throws Exception {
    // given - Raft's thread blocks on snapshot store calls while receiving a snapshot, so the
    // store must keep running even when the tenant's CPU budget is exhausted
    final var exhaustedRoot = temporaryFolder.newFolder("exhausted-snapshots").toPath();
    try (final var exhaustedScheduler = ActorScheduler.newActorScheduler().build()) {
      exhaustedScheduler.start();
      exhaustedScheduler.cpuBudgetGate().setExhausted(true);
      final var store =
          new FileBasedSnapshotStore(
              0,
              PARTITION_ID,
              exhaustedRoot,
              snapshotPath -> SnapshotFilesInfo.none(),
              meterRegistry);
      assertThat(exhaustedScheduler.submitActor(store)).succeedsWithin(Duration.ofSeconds(5));

      // when
      final var received = store.newReceivedSnapshot("1-1-1-1-1");
      assertThat(received).succeedsWithin(Duration.ofSeconds(5));
      final var aborted = received.join().abort();

      // then
      assertThat(aborted).succeedsWithin(Duration.ofSeconds(5));
      assertThat(store.closeAsync()).succeedsWithin(Duration.ofSeconds(5));
    }
  }

  @Test
  public void shouldLoadExistingSnapshot() throws IOException {
    // given
    final var persistedSnapshot = takeTransientSnapshot().persist().join();

    // when
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getCurrentSnapshotIndex()).isEqualTo(1L);
    assertThat(snapshotStore.getLatestSnapshot()).hasValue(persistedSnapshot);
  }

  @Test
  public void shouldLoadExistingSnapshotWithMetadata() {
    // given
    final var persistedSnapshot =
        takeTransientSnapshot()
            .withLastFollowupEventPosition(100L)
            .withMaxExportedPosition(90L)
            .persist()
            .join();

    // when
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getCurrentSnapshotIndex()).isEqualTo(1L);
    assertThat(snapshotStore.getLatestSnapshot()).hasValue(persistedSnapshot);
    final var latestSnapshot = snapshotStore.getLatestSnapshot().orElseThrow();
    assertThat(latestSnapshot.getMetadata()).isEqualTo(persistedSnapshot.getMetadata());
  }

  @Test
  public void shouldPersistTotalSizeInMetadata() throws IOException {
    // given / when
    final var persistedSnapshot =
        (FileBasedSnapshot) takeTransientSnapshotWithFiles(123L).persist().join();
    final long metadataSizeBytes =
        Files.size(
            persistedSnapshot.getPath().resolve(FileBasedSnapshotStoreImpl.METADATA_FILE_NAME));

    // then
    final long expectedSize = sumOfFileSizes(persistedSnapshot.getPath());
    assertThat(expectedSize).isPositive();
    assertThat(persistedSnapshot.getTotalSizeInBytes()).isEqualTo(expectedSize);
    assertThat(persistedSnapshot.getMetadata()).isNotNull();
    assertThat(persistedSnapshot.getMetadata().totalSizeBytes())
        .isEqualTo(expectedSize - metadataSizeBytes);
  }

  private static long sumOfFileSizes(final Path directory) throws IOException {
    try (final var files = Files.list(directory)) {
      return files
          .mapToLong(
              path -> {
                try {
                  return Files.size(path);
                } catch (final IOException e) {
                  throw new UncheckedIOException(e);
                }
              })
          .sum();
    }
  }

  @Test
  public void shouldPersistAndReloadTotalSnapshotSize() throws IOException {
    // given
    final long providerReportedSize = 1_000_000L;
    final var root = temporaryFolder.newFolder("with-provided-size").toPath();
    var store =
        createStore(
            root,
            snapshotPath ->
                new SnapshotFilesInfo(Map.of(), Map.of("table-0.sst", providerReportedSize)));

    // when
    final var persistedSnapshot =
        (FileBasedSnapshot) takeTransientSnapshotWithFiles(123L, store).persist().join();

    // then
    final var snapshotPath = persistedSnapshot.getPath();
    final long expectedSize =
        providerReportedSize
            + Files.size(snapshotPath.resolve("table-1.sst"))
            + Files.size(snapshotPath.resolve("table-2.sst"));
    final long expectedSizeWithMetadata =
        expectedSize
            + Files.size(snapshotPath.resolve(FileBasedSnapshotStoreImpl.METADATA_FILE_NAME));
    assertThat(persistedSnapshot.getTotalSizeInBytes()).isEqualTo(expectedSizeWithMetadata);
    assertThat(decodeMetadata(snapshotPath).totalSizeBytes()).isEqualTo(expectedSize);

    store.close();
    store = createStore(root);
    assertThat(store.getLatestSnapshot().orElseThrow().getTotalSizeInBytes())
        .isEqualTo(expectedSizeWithMetadata);
  }

  @Test
  public void shouldCalculateSizeWhenLoadingSnapshotWithoutPersistedSize() throws IOException {
    // given
    final var persistedSnapshot =
        (FileBasedSnapshot) takeTransientSnapshotWithFiles(123L).persist().join();
    downgradeMetadataToLegacy(persistedSnapshot);
    final var metadataPath =
        persistedSnapshot.getPath().resolve(FileBasedSnapshotStoreImpl.METADATA_FILE_NAME);
    final var legacyMetadataOnDisk = Files.readAllBytes(metadataPath);
    final long expectedSize = sumOfFileSizes(persistedSnapshot.getPath());

    // when
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getLatestSnapshot().orElseThrow().getTotalSizeInBytes())
        .isEqualTo(expectedSize);
    assertThat(Files.readAllBytes(metadataPath)).isEqualTo(legacyMetadataOnDisk);
    assertThat(decodeMetadata(persistedSnapshot.getPath()).totalSizeBytes()).isZero();

    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);
    assertThat(snapshotStore.getLatestSnapshot().orElseThrow().getTotalSizeInBytes())
        .isEqualTo(expectedSize);
  }

  @Test
  public void shouldNotLoadSnapshotWithoutMetadataFile() throws IOException {
    // given
    final var persistedSnapshot =
        (FileBasedSnapshot) takeTransientSnapshotWithFiles(123L).persist().join();
    Files.delete(
        persistedSnapshot.getPath().resolve(FileBasedSnapshotStoreImpl.METADATA_FILE_NAME));
    SnapshotInfos.persist(
        persistedSnapshot.getChecksumPath(), SnapshotInfos.calculate(persistedSnapshot.getPath()));

    // when
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getLatestSnapshot()).isEmpty();
  }

  private void downgradeMetadataToLegacy(final FileBasedSnapshot snapshot) throws IOException {
    final var legacyMetadata =
        ((FileBasedSnapshotMetadata) snapshot.getMetadata()).withTotalSizeBytes(0L);
    Files.write(
        snapshot.getPath().resolve(FileBasedSnapshotStoreImpl.METADATA_FILE_NAME),
        legacyMetadata.encode());
    SnapshotInfos.persist(snapshot.getChecksumPath(), SnapshotInfos.calculate(snapshot.getPath()));
  }

  private static FileBasedSnapshotMetadata decodeMetadata(final Path snapshotPath)
      throws IOException {
    return FileBasedSnapshotMetadata.decode(
        Files.readAllBytes(snapshotPath.resolve(FileBasedSnapshotStoreImpl.METADATA_FILE_NAME)));
  }

  @Test
  public void shouldLoadLatestSnapshotWhenMoreThanOneExistsAndDeleteOlder() throws IOException {
    // given
    final FileBasedSnapshotStore otherStore = createStore(rootDirectory);
    final var olderSnapshot = takeTransientSnapshot(1L, otherStore).persist().join();
    final var newerSnapshot =
        (FileBasedSnapshot) takeTransientSnapshot(2L, snapshotStore).persist().join();

    // when
    assertThat(snapshotsDir)
        .asInstanceOf(DirectoryAssert.factory())
        .as("ensure both the older and newer snapshots exist")
        .isDirectoryContainingAllOf(olderSnapshot.getPath(), newerSnapshot.getPath());
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getLatestSnapshot()).hasValue(newerSnapshot);
    assertThat(snapshotsDir)
        .asInstanceOf(DirectoryAssert.factory())
        .as("the older snapshots should have been deleted")
        .isDirectoryContainingExactly(newerSnapshot.getPath(), newerSnapshot.getChecksumPath());
  }

  @Test
  public void shouldNotLoadCorruptedSnapshot() throws Exception {
    // given
    final var persistedSnapshot = (FileBasedSnapshot) takeTransientSnapshot().persist().join();
    SnapshotInfos.persist(persistedSnapshot.getChecksumPath(), new SfvChecksumImpl());

    // when
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getLatestSnapshot()).isEmpty();
  }

  @Test
  public void shouldDeleteSnapshotWithoutChecksumFile() throws IOException {
    // given
    final var persistedSnapshot = (FileBasedSnapshot) takeTransientSnapshot().persist().join();
    Files.delete(persistedSnapshot.getChecksumPath());

    // when
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getLatestSnapshot()).isEmpty();
    assertThat(persistedSnapshot.getDirectory()).doesNotExist();
  }

  @Test
  public void shouldDeleteOlderSnapshotsWithCorruptChecksums() throws IOException {
    // given
    final var otherStore = createStore(rootDirectory);
    final var corruptOlderSnapshot =
        (FileBasedSnapshot) takeTransientSnapshot(1, otherStore).persist().join();
    SnapshotInfos.persist(corruptOlderSnapshot.getChecksumPath(), new SfvChecksumImpl());

    final var newerSnapshot =
        (FileBasedSnapshot) takeTransientSnapshot(2, snapshotStore).persist().join();

    // when
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getLatestSnapshot()).hasValue(newerSnapshot);
    assertThat(newerSnapshot.getDirectory()).exists();
    assertThat(newerSnapshot.getChecksumPath()).exists();
    assertThat(corruptOlderSnapshot.getDirectory()).doesNotExist();
    assertThat(corruptOlderSnapshot.getChecksumPath()).doesNotExist();
  }

  @Test
  public void shouldDeleteOlderSnapshotsWithMissingChecksums() throws IOException {
    // given
    final var otherStore = createStore(rootDirectory);
    final var corruptOlderSnapshot =
        (FileBasedSnapshot) takeTransientSnapshot(1, otherStore).persist().join();
    Files.delete(corruptOlderSnapshot.getChecksumPath());

    final var newerSnapshot =
        (FileBasedSnapshot) takeTransientSnapshot(2, snapshotStore).persist().join();

    // when
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getLatestSnapshot()).get().isEqualTo(newerSnapshot);
    assertThat(newerSnapshot.getDirectory()).exists();
    assertThat(newerSnapshot.getChecksumPath()).exists();
    assertThat(corruptOlderSnapshot.getDirectory()).doesNotExist();
    assertThat(corruptOlderSnapshot.getChecksumPath()).doesNotExist();
  }

  @Test
  public void shouldDeleteCorruptSnapshotsWhenAddingNewSnapshot() throws IOException {
    // given
    final var olderSnapshot =
        (FileBasedSnapshot) takeTransientSnapshot(1, snapshotStore).persist().join();
    final var otherStore = createStore(rootDirectory);

    // when - corrupting old snapshot and adding new valid snapshot
    SnapshotInfos.persist(olderSnapshot.getChecksumPath(), new SfvChecksumImpl());
    final var newerSnapshot =
        (FileBasedSnapshot) takeTransientSnapshot(2, otherStore).persist().join();

    // then -- valid snapshot is unaffected and corrupt snapshot is deleted
    assertThat(otherStore.getLatestSnapshot()).get().isEqualTo(newerSnapshot);
    assertThat(newerSnapshot.getDirectory()).exists();
    assertThat(newerSnapshot.getChecksumPath()).exists();
    assertThat(olderSnapshot.getDirectory()).doesNotExist();
    assertThat(olderSnapshot.getChecksumPath()).doesNotExist();
  }

  @Test
  public void shouldNotDeleteCorruptSnapshotWithoutValidSnapshot() throws IOException {
    // given
    final var otherStore = createStore(rootDirectory);
    final var corruptSnapshot =
        (FileBasedSnapshot) takeTransientSnapshot(1, otherStore).persist().join();
    SnapshotInfos.persist(corruptSnapshot.getChecksumPath(), new SfvChecksumImpl());

    // when
    snapshotStore.close();
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(snapshotStore.getLatestSnapshot()).isEmpty();
    assertThat(corruptSnapshot.getDirectory()).exists();
    assertThat(corruptSnapshot.getChecksumPath()).exists();
  }

  @Test
  public void shouldUseFileInfoProviderForChecksumsIfSupplied() throws IOException {
    // given
    final Map<String, Long> badChecksums = new HashMap<>();
    badChecksums.put(SNAPSHOT_CONTENT_FILE_NAME, 123L);
    final var testFileInfoProvider = new TestSnapshotFileInfoProvider(badChecksums);

    // when
    final var store =
        new FileBasedSnapshotStore(
            0, 1, rootDirectory, testFileInfoProvider, new SimpleMeterRegistry());
    scheduler.submitActor(store).join();
    final var takenSnapshot = (FileBasedSnapshot) takeTransientSnapshot(1, store).persist().join();

    // then
    final var persistedChecksums = SnapshotInfos.read(takenSnapshot.getChecksumPath());
    assertThat(persistedChecksums.getChecksums().get(SNAPSHOT_CONTENT_FILE_NAME)).isEqualTo(123L);
  }

  @Test
  public void shouldAbortPendingSnapshots() {
    // given
    takeTransientSnapshot();

    // when
    snapshotStore.abortPendingSnapshots().join();

    // then
    assertThat(snapshotsDir).isEmptyDirectory();
  }

  @Test
  public void shouldDeleteSnapshot() {
    // given
    final var persistedSnapshot = (FileBasedSnapshot) takeTransientSnapshot().persist().join();

    // when
    persistedSnapshot.delete();

    // then
    assertThat(persistedSnapshot.getPath()).doesNotExist();
  }

  @Test
  public void shouldNotDeleteReservedSnapshot() {
    // given
    final var reservedSnapshot = takeTransientSnapshot(1, snapshotStore).persist().join();
    reservedSnapshot.reserve().join();

    // when
    final var newSnapshot = takeTransientSnapshot(2, snapshotStore).persist().join();

    // then
    assertThat(snapshotStore.getAvailableSnapshots().join())
        .containsExactlyInAnyOrder(reservedSnapshot, newSnapshot);
    assertThat(reservedSnapshot.getPath()).exists();
    assertThat(newSnapshot.getPath()).exists();
  }

  @Test
  public void shouldReturnImmutableSnapshotCopyFromGetAvailableSnapshots() {
    // given
    final var firstSnapshot = takeTransientSnapshot(1, snapshotStore).persist().join();
    final var captured = snapshotStore.getAvailableSnapshots().join();
    assertThat(captured).containsExactly(firstSnapshot);

    // when - mutate the store by persisting a newer snapshot (which purges the unreserved first
    // one)
    final var secondSnapshot = takeTransientSnapshot(2, snapshotStore).persist().join();

    // then - previously returned set is unaffected and safe to iterate from another thread
    assertThat(captured).containsExactly(firstSnapshot);
    assertThat(snapshotStore.getAvailableSnapshots().join()).containsExactly(secondSnapshot);
  }

  @Test
  public void shouldNotReserveDeletedSnapshot() throws IOException {
    // given
    final var snapshotToReserve = takeTransientSnapshot(1, snapshotStore).persist().join();

    // when
    takeTransientSnapshot(2, snapshotStore).persist().join();

    // then
    assertThatThrownBy(() -> snapshotToReserve.reserve().join())
        .hasCauseInstanceOf(SnapshotNotFoundException.class);
  }

  @Test
  public void shouldDeleteReleasedSnapshot() {
    // given
    final var reservedSnapshot = takeTransientSnapshot(1, snapshotStore).persist().join();
    final var reservation = reservedSnapshot.reserve().join();

    // when
    reservation.release().join();
    final var newSnapshot = takeTransientSnapshot(3, snapshotStore).persist().join();

    // then
    assertThat(snapshotStore.getAvailableSnapshots().join()).containsExactly(newSnapshot);
    assertThat(reservedSnapshot.getPath()).doesNotExist();
    assertThat(newSnapshot.getPath()).exists();
  }

  @Test
  public void shouldNotDeleteReservedSnapshotUntilAllReservationsAreReleased() {
    // given
    final var reservedSnashot = takeTransientSnapshot(1, snapshotStore).persist().join();

    // first reservation
    final var reservation = reservedSnashot.reserve().join();
    // second reservation
    reservedSnashot.reserve().join();

    // when
    reservation.release();

    final var newSnapshot = takeTransientSnapshot(2, snapshotStore).persist().join();

    // then
    assertThat(snapshotStore.getAvailableSnapshots().join())
        .containsExactlyInAnyOrder(reservedSnashot, newSnapshot);
    assertThat(reservedSnashot.getPath()).exists();
    assertThat(newSnapshot.getPath()).exists();
  }

  @Test
  public void shouldDeleteSupersededSnapshotWhenItsLastReservationIsReleased() {
    // given - a snapshot superseded while reserved survives the newer snapshot's cleanup
    final var reservedSnapshot = takeTransientSnapshot(1, snapshotStore).persist().join();
    final var reservation = reservedSnapshot.reserve().join();
    final var newSnapshot = takeTransientSnapshot(2, snapshotStore).persist().join();
    assertThat(reservedSnapshot.getPath()).exists();
    final var compactionBoundChanges = new AtomicInteger();
    final var listener =
        new PersistedSnapshotListener() {
          @Override
          public void onNewSnapshot(final PersistedSnapshot newPersistedSnapshot) {}

          @Override
          public void onCompactionBoundChanged() {
            compactionBoundChanges.incrementAndGet();
            snapshotStore.removeSnapshotListener(this);
          }
        };
    snapshotStore.addSnapshotListener(listener).join();
    assertThat(snapshotStore.getCompactionBound().join()).isEqualTo(1L);

    // when
    reservation.release().join();

    // then - even on an idle partition the release moves the bound and notifies Raft
    assertThat(snapshotStore.getAvailableSnapshots().join()).containsExactly(newSnapshot);
    assertThat(reservedSnapshot.getPath()).doesNotExist();
    assertThat(compactionBoundChanges).hasValue(1);
    assertThat(snapshotStore.removeSnapshotListener(listener).join()).isFalse();
    assertThat(snapshotStore.getCompactionBound().join()).isEqualTo(newSnapshot.getIndex());
  }

  @Test
  public void shouldKeepLatestSnapshotWhenItsLastReservationIsReleased() {
    // given
    final var latestSnapshot = takeTransientSnapshot(1, snapshotStore).persist().join();
    final var reservation = latestSnapshot.reserve().join();

    // when
    reservation.release().join();

    // then
    assertThat(snapshotStore.getAvailableSnapshots().join()).containsExactly(latestSnapshot);
    assertThat(latestSnapshot.getPath()).exists();
  }

  @Test
  public void shouldRestartWithAReceivedSnapshot() throws IOException {
    // given
    final Map<String, Long> fileChecksums = new HashMap<>();
    final var fileContentChecksum = new CRC32C();
    fileContentChecksum.update(SNAPSHOT_CONTENT.getBytes(StandardCharsets.UTF_8));
    fileChecksums.put(SNAPSHOT_CONTENT_FILE_NAME, fileContentChecksum.getValue());
    final var receiverStorePath = temporaryFolder.newFolder("receiver").toPath();

    final var store =
        new FileBasedSnapshotStore(
            0,
            PARTITION_ID,
            receiverStorePath,
            new TestSnapshotFileInfoProvider(fileChecksums),
            new SimpleMeterRegistry());
    scheduler.submitActor(store);

    // when
    final var persistedSnapshot = takeTransientSnapshot().persist().join();
    final var receivedSnapshot = store.newReceivedSnapshot(persistedSnapshot.getId()).join();
    try (final var reader = persistedSnapshot.newChunkReader()) {
      while (reader.hasNext()) {
        receivedSnapshot.apply(reader.next()).join();
      }
    }

    receivedSnapshot.persist().join();

    // restart store will attempt to update the latest snapshot to the most recent one and check for
    // corruption.
    store.close();

    final var restartedStore =
        new FileBasedSnapshotStore(
            0,
            PARTITION_ID,
            receiverStorePath,
            new TestSnapshotFileInfoProvider(fileChecksums),
            new SimpleMeterRegistry());
    scheduler.submitActor(restartedStore).join();

    assertThat(restartedStore.getLatestSnapshot())
        .describedAs(
            "The latest snapshot is not detected as corrupted and should be loaded after restart")
        .hasValueSatisfying(s -> assertThat(s.getId()).isEqualTo(persistedSnapshot.getId()));
  }

  @Test
  public void shouldRestartWithAChunkedReceivedSnapshot() throws IOException {
    // given
    final Map<String, Long> fileChecksums = new HashMap<>();
    final var fileContentChecksum = new CRC32C();
    fileContentChecksum.update(SNAPSHOT_CONTENT.getBytes(StandardCharsets.UTF_8));
    fileChecksums.put(SNAPSHOT_CONTENT_FILE_NAME, fileContentChecksum.getValue());
    final var receiverStorePath = temporaryFolder.newFolder("receiver").toPath();

    final var store =
        new FileBasedSnapshotStore(
            0,
            PARTITION_ID,
            receiverStorePath,
            new TestSnapshotFileInfoProvider(fileChecksums),
            new SimpleMeterRegistry());
    scheduler.submitActor(store);

    // when
    final var persistedSnapshot = takeTransientSnapshot().persist().join();
    final var receivedSnapshot = store.newReceivedSnapshot(persistedSnapshot.getId()).join();
    try (final var reader = persistedSnapshot.newChunkReader()) {
      reader.setMaximumChunkSize(2);
      while (reader.hasNext()) {
        receivedSnapshot.apply(reader.next()).join();
      }
    }

    receivedSnapshot.persist().join();

    store.close();

    final var restartedStore =
        new FileBasedSnapshotStore(
            0,
            PARTITION_ID,
            receiverStorePath,
            new TestSnapshotFileInfoProvider(fileChecksums),
            new SimpleMeterRegistry());
    scheduler.submitActor(restartedStore).join();

    // then
    assertThat(restartedStore.getLatestSnapshot())
        .describedAs(
            "The latest snapshot is not detected as corrupted and should be loaded after restart")
        .hasValueSatisfying(s -> assertThat(s.getId()).isEqualTo(persistedSnapshot.getId()));
  }

  @Test
  public void shouldCreateASnapshotForBootstrap() throws IOException {
    // given
    final var transientSnapshot = takeTransientSnapshotWithFiles(123L);
    final var persistedSnapshot = transientSnapshot.persist().join();

    // when
    final var copiedSnapshot =
        snapshotStore.copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles).join();

    // then
    assertThat(copiedSnapshot)
        .satisfies(
            s -> {
              assertThat(s.getId()).startsWith("1-1-0-0-0-");
              assertThat(s.getPath().getFileName().toString()).startsWith("1-1-0-0-0-");
              assertThat(s.getTotalSizeInBytes()).isGreaterThan(0);
              assertThat(s.getMetadata())
                  .isEqualTo(
                      FileBasedSnapshotMetadata.forBootstrap(
                          FileBasedSnapshotStoreImpl.VERSION, s.getMetadata().totalSizeBytes()));
            });

    assertThat(snapshotStore.getBootstrapSnapshot())
        .isPresent()
        .satisfies(sn -> assertThat(sn.get().getId()).isEqualTo(copiedSnapshot.getId()));
  }

  @Test
  public void shouldNotReplaceLatestSnapshotWithSnapshotForBootstrap() throws IOException {
    // given
    final var persistedSnapshot = takeTransientSnapshotWithFiles(123L).persist().join();

    // when
    snapshotStore.copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles).join();

    // then
    assertThat(snapshotStore.getLatestSnapshot()).hasValue(persistedSnapshot);
  }

  @Test
  public void shouldKeepLatestSnapshotWhenDeletingSnapshotForBootstrap() throws IOException {
    // given
    final var persistedSnapshot = takeTransientSnapshotWithFiles(123L).persist().join();
    snapshotStore.copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles).join();

    // when
    snapshotStore.deleteBootstrapSnapshots().join();

    // then
    assertThat(snapshotStore.getLatestSnapshot())
        .hasValueSatisfying(
            snapshot -> {
              assertThat(snapshot).isEqualTo(persistedSnapshot);
              assertThat(snapshot.getPath()).exists();
            });
  }

  @Test
  public void shouldRestoreASnapshotForBootstrapCorrectly() throws IOException {
    // given
    final var transientSnapshot = takeTransientSnapshotWithFiles(123L);
    final var persistedSnapshot = transientSnapshot.persist().join();

    // when
    final var copiedSnapshot =
        snapshotStore.copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles).join();

    snapshotStore.delete().join();

    final var files = copiedSnapshot.files();
    snapshotStore.restore(copiedSnapshot.getId(), files);

    // then
    assertThat(snapshotStore.getBootstrapSnapshot())
        .isPresent()
        .satisfies(sn -> assertThat(sn.get().getId()).isEqualTo(copiedSnapshot.getId()));

    assertThat(snapshotStore.getLatestSnapshot())
        .isPresent()
        .satisfies(s -> assertThat(s.get().getId()).isEqualTo(copiedSnapshot.getId()));

    assertThat(rootDirectory.resolve("snapshots"))
        .isDirectoryContaining(p -> p.getFileName().toString().startsWith("1-1-0-0-0"));
  }

  @Test
  public void shouldDeleteAllBootstrapSnapshots() throws IOException {
    // given
    final var persistedSnapshot = takeTransientSnapshotWithFiles(2L).persist().join();
    final var copied =
        snapshotStore.copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles).join();

    assertThat(copied)
        .satisfies(
            snapshot -> {
              final var path = snapshot.getPath();
              assertThat(path).exists();
              assertThat(path.getParent().getFileName().toString())
                  .isEqualTo("bootstrap-snapshots");
            });

    // when
    snapshotStore.deleteBootstrapSnapshots().join();

    // then
    assertThat(copied)
        .satisfies(
            snapshot -> {
              final var path = snapshot.getPath();
              assertThat(path).doesNotExist();
            });

    assertThat(snapshotStore.getBootstrapSnapshot()).isEmpty();
  }

  @Test
  public void shouldNotTakeMoreThanOneSnapshotForBootstrap() throws IOException {
    // given
    final var transientSnapshot = takeTransientSnapshotWithFiles(123L);
    final var persistedSnapshot = transientSnapshot.persist().join();
    // when
    snapshotStore.copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles).join();

    // then
    assertThatThrownBy(
            (() ->
                snapshotStore
                    .copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles)
                    .join()))
        .hasMessageContaining("Destination folder already exists");
  }

  @Test
  public void shouldDeleteLeftoverBootstrapSnapshotOnStart() throws IOException {
    // given - a bootstrap snapshot exists when the process dies without closing the store
    final var persistedSnapshot = takeTransientSnapshotWithFiles(123L).persist().join();
    final var leftover =
        snapshotStore.copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles).join();

    // when
    snapshotStore = createStore(rootDirectory);

    // then
    assertThat(leftover.getPath()).doesNotExist();
    assertThat(rootDirectory.resolve(FileBasedSnapshotStoreImpl.SNAPSHOTS_BOOTSTRAP_DIRECTORY))
        .isEmptyDirectory();
    assertThat(snapshotStore.getLatestSnapshot()).hasValue(persistedSnapshot);
  }

  @Test
  public void shouldCreateSnapshotForBootstrapAfterRestartWithPartialBootstrapSnapshot()
      throws IOException {
    // given - the process died while copying a snapshot for bootstrap
    final var persistedSnapshot = takeTransientSnapshotWithFiles(123L).persist().join();
    final var partialCopy =
        rootDirectory
            .resolve(FileBasedSnapshotStoreImpl.SNAPSHOTS_BOOTSTRAP_DIRECTORY)
            .resolve(FileBasedSnapshotId.forBoostrap(0).getSnapshotIdAsString());
    createSnapshotDir(partialCopy);

    // when
    snapshotStore = createStore(rootDirectory);
    final var copiedSnapshot =
        snapshotStore.copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles).join();

    // then
    assertThat(copiedSnapshot.isBootstrap()).isTrue();
    assertThat(snapshotStore.getBootstrapSnapshot()).hasValue(copiedSnapshot);
  }

  @Test
  public void shouldDeleteRestoredBootstrapSnapshotWhenNeeded() throws IOException {
    // given
    final var transientSnapshot = takeTransientSnapshotWithFiles(123L);
    final var persistedSnapshot = transientSnapshot.persist().join();
    final var copiedSnapshot =
        snapshotStore.copyForBootstrap(persistedSnapshot, SnapshotCopyUtil::copyAllFiles).join();
    assertThat(copiedSnapshot.isBootstrap()).isTrue();
    snapshotStore.delete().join();
    snapshotStore.restore(copiedSnapshot).join();

    // when
    // we take another snapshot
    final var newTransientSnapshot = takeTransientSnapshotWithFiles(1000L);
    final var newPersistedSnapshot = newTransientSnapshot.persist().join();

    // then
    assertThat(snapshotStore.getCompactionBound())
        .succeedsWithin(Duration.ofSeconds(1))
        .isEqualTo(newPersistedSnapshot.getIndex());
  }

  private boolean createSnapshotDir(final Path path) {
    try {
      FileUtil.ensureDirectoryExists(path);
      Files.write(
          path.resolve(SNAPSHOT_CONTENT_FILE_NAME),
          SNAPSHOT_CONTENT.getBytes(),
          CREATE_NEW,
          StandardOpenOption.WRITE);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
    return true;
  }

  private TransientSnapshot takeTransientSnapshot() {
    return takeTransientSnapshot(1L, snapshotStore);
  }

  private TransientSnapshot takeTransientSnapshotWithFiles(final long index) {
    return takeTransientSnapshotWithFiles(index, snapshotStore);
  }

  private TransientSnapshot takeTransientSnapshotWithFiles(
      final long index, final FileBasedSnapshotStore store) {
    final var transientSnapshot = store.newTransientSnapshot(index, 1, 123L, 0, false).get();

    final var snapshotFileNames =
        List.of("zeebe.metadata", "table-0.sst", "table-1.sst", "table-2.sst");
    transientSnapshot
        .take(
            path -> {
              try {
                FileUtil.ensureDirectoryExists(path);
                for (final var filename : snapshotFileNames) {
                  final var file = new File(path.toString(), filename);
                  file.createNewFile();
                  try (final var fos = new FileOutputStream(file)) {
                    fos.write("test".getBytes());
                    fos.flush();
                  }
                }
                FileUtil.flushDirectory(path);
              } catch (final IOException e) {
                throw new RuntimeException(e);
              }
            })
        .join();
    return transientSnapshot;
  }

  private TransientSnapshot takeTransientSnapshot(
      final long index, final FileBasedSnapshotStore store) {
    final var transientSnapshot = store.newTransientSnapshot(index, 1, 1, 0, false).get();
    transientSnapshot.take(this::createSnapshotDir);
    return transientSnapshot;
  }

  private FileBasedSnapshotStore createStore(final Path root) {
    return createStore(root, snapshotPath -> SnapshotFilesInfo.none());
  }

  private FileBasedSnapshotStore createStore(
      final Path root, final SnapshotFileInfoProvider fileInfoProvider) {
    final var store = new FileBasedSnapshotStore(0, 1, root, fileInfoProvider, meterRegistry);
    scheduler.submitActor(store).join();

    return store;
  }
}
