/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.segment.SnapshotManifest.FileEntry;
import io.camunda.zeebe.backup.upload.SnapshotArchive.ArchivedSnapshot;
import io.camunda.zeebe.backup.upload.SnapshotArchive.DownloadedSnapshot;
import io.camunda.zeebe.backup.upload.SnapshotArchive.UploadResult;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SnapshotArchiveTest {

  private static final LogId LOG_ID = new LogId("cluster-1", "tenant-a", 2);
  private static final UUID HISTORY_ID = UUID.fromString("11111111-2222-3333-4444-555555555555");
  private static final Instant FIXED_NOW = Instant.parse("2026-04-01T12:00:00Z");

  @TempDir Path tempDir;

  @Test
  void shouldUploadSnapshotFilesAndWriteManifestLast() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final List<String> writeOrder = new ArrayList<>();
    final var recordingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void put(final String key, final byte[] data) {
            writeOrder.add("put:" + key);
            super.put(key, data);
          }

          @Override
          public void putFile(final String key, final Path file) {
            writeOrder.add("putFile:" + key);
            super.putFile(key, file);
          }
        };
    final var archive = new SnapshotArchive(recordingStore, InstantSource.fixed(FIXED_NOW));
    final var snapshot =
        createSnapshot(
            "100-1-50-200-0",
            100L,
            1L,
            50L,
            40L,
            45L,
            Map.of("000001.sst", "sst-data", "CURRENT", "MANIFEST-000001\n"),
            "checksum-bytes");

    // when
    final UploadResult result = archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));

    // then
    final String prefix = LOG_ID.snapshotPrefix("100-1-50-200-0");
    final String manifestKey = LOG_ID.snapshotManifestKey("100-1-50-200-0");
    assertThat(result.alreadyPresent()).isFalse();
    assertThat(result.uploadedBytes()).isPositive();
    assertThat(result.objectKeys())
        .containsExactly(
            prefix + "000001.sst",
            prefix + "100-1-50-200-0.checksum",
            prefix + "CURRENT",
            manifestKey);
    assertThat(writeOrder)
        .containsExactly(
            "putFile:" + prefix + "000001.sst",
            "putFile:" + prefix + "100-1-50-200-0.checksum",
            "putFile:" + prefix + "CURRENT",
            "put:" + manifestKey);

    final SnapshotManifest manifest = result.manifest();
    assertThat(manifest.snapshotId()).isEqualTo("100-1-50-200-0");
    assertThat(manifest.index()).isEqualTo(100L);
    assertThat(manifest.term()).isEqualTo(1L);
    assertThat(manifest.processedPosition()).isEqualTo(50L);
    assertThat(manifest.minExportedPosition()).isEqualTo(40L);
    assertThat(manifest.maxExportedPosition()).isEqualTo(45L);
    assertThat(manifest.historyId()).contains(HISTORY_ID);
    assertThat(manifest.uploadedAt()).isEqualTo(FIXED_NOW);
    assertThat(manifest.files())
        .extracting(FileEntry::name)
        .containsExactly("000001.sst", "100-1-50-200-0.checksum", "CURRENT");
  }

  @Test
  void shouldDeduplicateWhenManifestAlreadyExists() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final var putCount = new AtomicInteger();
    final var countingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void put(final String key, final byte[] data) {
            putCount.incrementAndGet();
            super.put(key, data);
          }

          @Override
          public void putFile(final String key, final Path file) {
            putCount.incrementAndGet();
            super.putFile(key, file);
          }
        };
    final var archive = new SnapshotArchive(countingStore, InstantSource.fixed(FIXED_NOW));
    final var snapshot =
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("a.sst", "abc"), "chk");
    final UploadResult first = archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
    final int putsAfterFirst = putCount.get();

    // when
    final UploadResult second = archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));

    // then
    assertThat(second.alreadyPresent()).isTrue();
    assertThat(second.uploadedBytes()).isZero();
    assertThat(second.manifest()).isEqualTo(first.manifest());
    assertThat(second.objectKeys()).isEqualTo(first.objectKeys());
    assertThat(putCount.get()).isEqualTo(putsAfterFirst);
  }

  @Test
  void shouldIgnoreIncompleteSnapshotWithoutManifestInListComplete() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(FIXED_NOW));
    final var complete =
        createSnapshot("200-1-80-300-0", 200L, 1L, 80L, 70L, 75L, Map.of("a.sst", "data"), "chk");
    archive.uploadIfAbsent(LOG_ID, complete, Optional.of(HISTORY_ID));

    // Simulate a crashed upload that wrote data files without manifest.json
    store.put(LOG_ID.snapshotPrefix("300-1-90-400-0") + "000001.sst", new byte[] {1, 2, 3});
    // Also place a nested manifest.json that is not a direct child of snapshots/
    store.put(LOG_ID.snapshotPrefix("300-1-90-400-0") + "nested/manifest.json", new byte[] {1});

    // when
    final List<ArchivedSnapshot> listed = archive.listComplete(LOG_ID);

    // then
    assertThat(listed).extracting(a -> a.manifest().snapshotId()).containsExactly("200-1-80-300-0");
  }

  @Test
  void shouldListCompleteSnapshotsOrderedNewestFirst() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(FIXED_NOW));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("50-1-20-60-0", 50L, 1L, 20L, 10L, 15L, Map.of("a", "1"), "c"),
        Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("200-1-80-250-0", 200L, 1L, 80L, 70L, 75L, Map.of("a", "2"), "c"),
        Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("200-2-85-260-0", 200L, 2L, 85L, 70L, 75L, Map.of("a", "3"), "c"),
        Optional.of(HISTORY_ID));

    // when
    final List<ArchivedSnapshot> listed = archive.listComplete(LOG_ID);

    // then
    assertThat(listed)
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("200-2-85-260-0", "200-1-80-250-0", "50-1-20-60-0");
  }

  @Test
  void shouldFindNewestEligibleCompleteSnapshot() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(FIXED_NOW));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("50-1-20-60-0", 50L, 1L, 20L, 10L, 15L, Map.of("a", "1"), "c"),
        Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("1000-1-99-50-0", 1000L, 1L, 99L, 50L, 50L, Map.of("a", "2"), "c"),
        Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("200-1-80-250-0", 200L, 1L, 80L, 70L, 75L, Map.of("a", "3"), "c"),
        Optional.of(HISTORY_ID));

    // when
    final var newest = archive.newestComplete(LOG_ID, manifest -> manifest.index() < 1000);
    final var none = archive.newestComplete(LOG_ID, manifest -> false);

    // then
    assertThat(newest).map(SnapshotManifest::snapshotId).hasValue("200-1-80-250-0");
    assertThat(none).isEmpty();
  }

  @Test
  void shouldOrderSnapshotsByNumericPositionsAcrossDigitBoundaries() throws Exception {
    // given - same index and term; snapshot IDs sort differently as strings than numerically
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(FIXED_NOW));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("1000-1-99-50-0", 1000L, 1L, 99L, 50L, 50L, Map.of("a", "1"), "c"),
        Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("1000-1-500-99-0", 1000L, 1L, 500L, 99L, 99L, Map.of("a", "2"), "c"),
        Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("1000-1-500-100-0", 1000L, 1L, 500L, 100L, 100L, Map.of("a", "3"), "c"),
        Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("1000-1-100-50-0", 1000L, 1L, 100L, 50L, 50L, Map.of("a", "4"), "c"),
        Optional.of(HISTORY_ID));

    // when
    final List<ArchivedSnapshot> listed = archive.listComplete(LOG_ID);

    // then - processed position 100 > 99 and exported position 100 > 99
    assertThat(listed)
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly(
            "1000-1-500-100-0", "1000-1-500-99-0", "1000-1-100-50-0", "1000-1-99-50-0");
    assertThat(SnapshotArchive.compareManifests(listed.get(0).manifest(), listed.get(1).manifest()))
        .isPositive();
  }

  @Test
  void shouldRankNewerEqualProgressSnapshotFirstWhenOlderFinishesUploadingLater() throws Exception {
    // given - a forced snapshot keeps index, term, processed and minimum exported position, but a
    // newer one can only have a higher maximum exported position; the older upload finishes last
    final var store = new InMemoryObjectStore();
    final var now = new AtomicReference<>(FIXED_NOW);
    final var archive = new SnapshotArchive(store, now::get);
    final var newer =
        archive.uploadIfAbsent(
            LOG_ID,
            createSnapshot("100-1-50-40-1", 100L, 1L, 50L, 40L, 48L, Map.of("a", "1"), "c"),
            Optional.of(HISTORY_ID));
    now.set(FIXED_NOW.plusSeconds(1));
    final var older =
        archive.uploadIfAbsent(
            LOG_ID,
            createSnapshot("100-1-50-40-9", 100L, 1L, 50L, 40L, 45L, Map.of("a", "2"), "c"),
            Optional.of(HISTORY_ID));

    // when
    final List<ArchivedSnapshot> listed = archive.listComplete(LOG_ID);

    // then
    assertThat(listed)
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("100-1-50-40-1", "100-1-50-40-9");
    assertThat(SnapshotArchive.compareManifests(newer.manifest(), older.manifest())).isPositive();
  }

  @Test
  void shouldOrderIndistinguishableSnapshotsBySnapshotIdRegardlessOfUploadTime() throws Exception {
    // given - two snapshots with identical progress, uploaded in both possible orders
    final var now = new AtomicReference<>(FIXED_NOW);
    final var firstStore = new InMemoryObjectStore();
    final var firstArchive = new SnapshotArchive(firstStore, now::get);
    final var secondStore = new InMemoryObjectStore();
    final var secondArchive = new SnapshotArchive(secondStore, now::get);
    final var low = createSnapshot("100-1-50-40-1", 100L, 1L, 50L, 40L, 45L, Map.of("a", "1"), "c");
    final var high =
        createSnapshot("100-1-50-40-9", 100L, 1L, 50L, 40L, 45L, Map.of("a", "2"), "c");

    // when
    firstArchive.uploadIfAbsent(LOG_ID, low, Optional.of(HISTORY_ID));
    secondArchive.uploadIfAbsent(LOG_ID, high, Optional.of(HISTORY_ID));
    now.set(FIXED_NOW.plusSeconds(1));
    firstArchive.uploadIfAbsent(LOG_ID, high, Optional.of(HISTORY_ID));
    secondArchive.uploadIfAbsent(LOG_ID, low, Optional.of(HISTORY_ID));

    // then
    assertThat(firstArchive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("100-1-50-40-9", "100-1-50-40-1");
    assertThat(secondArchive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("100-1-50-40-9", "100-1-50-40-1");
  }

  @Test
  void shouldSkipSnapshotDeletedConcurrentlyBetweenListAndGet() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(backing, InstantSource.fixed(FIXED_NOW));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("a.sst", "x"), "c"),
        Optional.of(HISTORY_ID));
    archive.uploadIfAbsent(
        LOG_ID,
        createSnapshot("200-1-80-300-0", 200L, 1L, 80L, 70L, 75L, Map.of("a.sst", "y"), "c"),
        Optional.of(HISTORY_ID));
    final String disappearingKey = LOG_ID.snapshotManifestKey("100-1-50-200-0");
    final ObjectStore racingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public Optional<byte[]> get(final String key) {
            if (key.equals(disappearingKey)) {
              return Optional.empty();
            }
            return super.get(key);
          }
        };
    final var racingArchive = new SnapshotArchive(racingStore, InstantSource.fixed(FIXED_NOW));

    // when
    final List<ArchivedSnapshot> listed = racingArchive.listComplete(LOG_ID);

    // then
    assertThat(listed).extracting(a -> a.manifest().snapshotId()).containsExactly("200-1-80-300-0");
  }

  @Test
  void shouldDownloadSnapshotFilesAndVerifySizes() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(FIXED_NOW));
    final var snapshot =
        createSnapshot(
            "100-1-50-200-0",
            100L,
            1L,
            50L,
            40L,
            45L,
            Map.of("000001.sst", "sst-payload", "CURRENT", "MANIFEST-000001"),
            "checksum-content");
    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
    final Path targetDir = tempDir.resolve("downloaded");

    // when
    final DownloadedSnapshot downloaded = archive.download(LOG_ID, "100-1-50-200-0", targetDir);

    // then
    assertThat(downloaded.manifest().snapshotId()).isEqualTo("100-1-50-200-0");
    assertThat(downloaded.files().keySet())
        .containsExactlyInAnyOrder("000001.sst", "CURRENT", "100-1-50-200-0.checksum");
    assertThat(Files.readString(downloaded.files().get("000001.sst"))).isEqualTo("sst-payload");
    assertThat(Files.readString(downloaded.files().get("CURRENT"))).isEqualTo("MANIFEST-000001");
    assertThat(Files.readString(downloaded.files().get("100-1-50-200-0.checksum")))
        .isEqualTo("checksum-content");
  }

  @Test
  void shouldFailDownloadWhenManifestMissing() {
    // given
    final var archive = new SnapshotArchive(new InMemoryObjectStore());

    // when / then
    assertThatThrownBy(() -> archive.download(LOG_ID, "missing-snap", tempDir.resolve("out")))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("manifest");
  }

  @Test
  void shouldFailDownloadWhenListedDataFileIsMissing() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(FIXED_NOW));
    final var snapshot =
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("000001.sst", "abc"), "c");
    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
    store.delete(LOG_ID.snapshotPrefix("100-1-50-200-0") + "000001.sst");

    // when / then
    assertThatThrownBy(() -> archive.download(LOG_ID, "100-1-50-200-0", tempDir.resolve("out")))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("000001.sst");
  }

  @Test
  void shouldFailDownloadWhenFileSizeMismatchesManifest() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var archive = new SnapshotArchive(store, InstantSource.fixed(FIXED_NOW));
    final var snapshot =
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("000001.sst", "abc"), "c");
    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
    store.put(
        LOG_ID.snapshotPrefix("100-1-50-200-0") + "000001.sst",
        "truncated".getBytes(StandardCharsets.UTF_8));

    // when / then
    assertThatThrownBy(() -> archive.download(LOG_ID, "100-1-50-200-0", tempDir.resolve("out")))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("size mismatch");
  }

  @Test
  void shouldRejectPathTraversalFileNameOnDownload() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var maliciousManifest =
        new SnapshotManifest(
            "bad-snap",
            10L,
            1L,
            5L,
            1L,
            5L,
            5L,
            Optional.of(HISTORY_ID),
            FIXED_NOW,
            List.of(new FileEntry("../escape.sst", 3L)));
    store.put(LOG_ID.snapshotManifestKey("bad-snap"), maliciousManifest.toJson());
    final var archive = new SnapshotArchive(store);

    // when / then
    assertThatThrownBy(() -> archive.download(LOG_ID, "bad-snap", tempDir.resolve("out")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Invalid snapshot file name");
  }

  @Test
  void shouldDeleteManifestFirstThenRemainingObjects() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final List<String> deleteOrder = new ArrayList<>();
    final var recordingStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void delete(final String key) {
            deleteOrder.add("delete:" + key);
            super.delete(key);
          }

          @Override
          public void deletePrefix(final String prefix) {
            deleteOrder.add("deletePrefix:" + prefix);
            super.deletePrefix(prefix);
          }
        };
    final var archive = new SnapshotArchive(recordingStore, InstantSource.fixed(FIXED_NOW));
    final var snapshot =
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("000001.sst", "abc"), "c");
    archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));

    // when
    archive.delete(LOG_ID, "100-1-50-200-0");

    // then
    assertThat(deleteOrder)
        .containsExactly(
            "delete:" + LOG_ID.snapshotManifestKey("100-1-50-200-0"),
            "deletePrefix:" + LOG_ID.snapshotPrefix("100-1-50-200-0"));
    assertThat(backing.list(LOG_ID.snapshotPrefix("100-1-50-200-0"), null, 100)).isEmpty();
  }

  @Test
  void shouldSucceedIdempotentlyWhenDeletingAbsentSnapshot() {
    // given
    final var archive = new SnapshotArchive(new InMemoryObjectStore());

    // when / then (does not throw)
    archive.delete(LOG_ID, "does-not-exist");
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
  }

  @Test
  void shouldShareInFlightUploadAcrossArchiveInstancesWithoutDuplicateFileCopies()
      throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final var firstPutStarted = new CountDownLatch(1);
    final var releaseFirstPut = new CountDownLatch(1);
    final var filePuts = new AtomicInteger();
    final ObjectStore gatedStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void putFile(final String key, final Path file) {
            filePuts.incrementAndGet();
            firstPutStarted.countDown();
            try {
              releaseFirstPut.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            super.putFile(key, file);
          }
        };
    final var archiveA = new SnapshotArchive(gatedStore, InstantSource.fixed(FIXED_NOW));
    final var archiveB = new SnapshotArchive(gatedStore, InstantSource.fixed(FIXED_NOW));
    final var snapshot =
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("000001.sst", "abc"), "c");

    // when - two concurrent uploads on distinct archive instances sharing the same ObjectStore
    final var pool = Executors.newSingleThreadExecutor();
    final var secondFuture =
        new FutureTask<>(() -> archiveB.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID)));
    final var secondCaller = new Thread(secondFuture, "second-snapshot-upload");
    try {
      final var firstFuture =
          pool.submit(() -> archiveA.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID)));
      assertThat(firstPutStarted.await(5, TimeUnit.SECONDS)).isTrue();
      secondCaller.start();
      awaitBlockedOnActiveOperation(secondCaller);
      releaseFirstPut.countDown();

      final UploadResult first = firstFuture.get(5, TimeUnit.SECONDS);
      final UploadResult second = secondFuture.get(5, TimeUnit.SECONDS);

      // then - each file was uploaded once (1 sst + 1 checksum), second caller shared the result
      assertThat(filePuts.get()).isEqualTo(2);
      assertThat(first.alreadyPresent()).isFalse();
      assertThat(second.alreadyPresent()).isTrue();
      assertThat(second.uploadedBytes()).isZero();
      assertThat(second.manifest()).isEqualTo(first.manifest());
    } finally {
      releaseFirstPut.countDown();
      pool.shutdownNow();
      secondCaller.interrupt();
      secondCaller.join(TimeUnit.SECONDS.toMillis(5));
    }
  }

  @Test
  void shouldSerializeOverlappingUploadAndDeleteAcrossArchiveInstances() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final var deletePrefixStarted = new CountDownLatch(1);
    final var releaseDeletePrefix = new CountDownLatch(1);
    final ObjectStore gatedStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void deletePrefix(final String prefix) {
            deletePrefixStarted.countDown();
            try {
              releaseDeletePrefix.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            super.deletePrefix(prefix);
          }
        };
    final var uploaderArchive = new SnapshotArchive(gatedStore, InstantSource.fixed(FIXED_NOW));
    final var deleterArchive = new SnapshotArchive(gatedStore, InstantSource.fixed(FIXED_NOW));
    final var snapshot =
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("000001.sst", "abc"), "c");
    uploaderArchive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));

    // when - delete pauses mid-deletePrefix while a concurrent upload starts for the same snapshot
    final var pool = Executors.newSingleThreadExecutor();
    final var uploadFuture =
        new FutureTask<>(
            () -> uploaderArchive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID)));
    final var uploadCaller = new Thread(uploadFuture, "overlapping-snapshot-upload");
    try {
      final var deleteFuture = pool.submit(() -> deleterArchive.delete(LOG_ID, "100-1-50-200-0"));
      assertThat(deletePrefixStarted.await(5, TimeUnit.SECONDS)).isTrue();
      uploadCaller.start();
      awaitBlockedOnActiveOperation(uploadCaller);
      releaseDeletePrefix.countDown();

      deleteFuture.get(5, TimeUnit.SECONDS);
      final UploadResult uploaded = uploadFuture.get(5, TimeUnit.SECONDS);

      // then - upload waited for deletePrefix to finish, so the resulting snapshot is intact and
      // downloadable
      assertThat(uploaded.alreadyPresent()).isFalse();
      final DownloadedSnapshot downloaded =
          uploaderArchive.download(LOG_ID, "100-1-50-200-0", tempDir.resolve("restored-overlap"));
      assertThat(downloaded.files()).containsKeys("000001.sst", "100-1-50-200-0.checksum");
    } finally {
      releaseDeletePrefix.countDown();
      pool.shutdownNow();
      uploadCaller.interrupt();
      uploadCaller.join(TimeUnit.SECONDS.toMillis(5));
    }
  }

  @Test
  void shouldSerializeUploadAndDeleteAcrossNestedDecoratorsOfOneStore() throws Exception {
    // given - the deleting and uploading archives see one store through different decorators,
    // one of them nested two levels deep
    final var backing = new InMemoryObjectStore();
    final var deletePrefixStarted = new CountDownLatch(1);
    final var releaseDeletePrefix = new CountDownLatch(1);
    final ObjectStore gatedView =
        new ForwardingObjectStore(new ForwardingObjectStore(backing) {}) {
          @Override
          public void deletePrefix(final String prefix) {
            deletePrefixStarted.countDown();
            try {
              releaseDeletePrefix.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            super.deletePrefix(prefix);
          }
        };
    final var deleterArchive = new SnapshotArchive(gatedView, InstantSource.fixed(FIXED_NOW));
    final var uploaderArchive =
        new SnapshotArchive(new ForwardingObjectStore(backing) {}, InstantSource.fixed(FIXED_NOW));
    final var snapshot =
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("000001.sst", "abc"), "c");
    uploaderArchive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));

    // when - an upload of the same snapshot starts while the delete pauses in deletePrefix
    final var pool = Executors.newSingleThreadExecutor();
    final var uploadFuture =
        new FutureTask<>(
            () -> uploaderArchive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID)));
    final var uploadCaller = new Thread(uploadFuture, "nested-view-snapshot-upload");
    try {
      final var deleteFuture = pool.submit(() -> deleterArchive.delete(LOG_ID, "100-1-50-200-0"));
      assertThat(deletePrefixStarted.await(5, TimeUnit.SECONDS)).isTrue();
      uploadCaller.start();
      awaitBlockedOnActiveOperation(uploadCaller);
      releaseDeletePrefix.countDown();

      deleteFuture.get(5, TimeUnit.SECONDS);
      final UploadResult uploaded = uploadFuture.get(5, TimeUnit.SECONDS);

      // then - the upload waited for the delete, so it re-uploaded an intact snapshot
      assertThat(uploaded.alreadyPresent()).isFalse();
      final DownloadedSnapshot downloaded =
          uploaderArchive.download(LOG_ID, "100-1-50-200-0", tempDir.resolve("restored-nested"));
      assertThat(downloaded.files()).containsKeys("000001.sst", "100-1-50-200-0.checksum");
    } finally {
      releaseDeletePrefix.countDown();
      pool.shutdownNow();
      uploadCaller.interrupt();
      uploadCaller.join(TimeUnit.SECONDS.toMillis(5));
    }
  }

  @Test
  void shouldShareInFlightUploadAcrossDistinctStoreViewsWithSameCoordinationKey() throws Exception {
    // given - two separately created views of one backend, as two lazily opened layered stores
    final var backing = new InMemoryObjectStore();
    final var firstPutStarted = new CountDownLatch(1);
    final var releaseFirstPut = new CountDownLatch(1);
    final var filePuts = new AtomicInteger();
    final Supplier<ObjectStore> gatedView =
        () ->
            new ForwardingObjectStore(backing) {
              @Override
              public void putFile(final String key, final Path file) {
                filePuts.incrementAndGet();
                firstPutStarted.countDown();
                try {
                  releaseFirstPut.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                super.putFile(key, file);
              }
            };
    final var coordinationKey = new Object();
    final var archiveA =
        new SnapshotArchive(gatedView.get(), InstantSource.fixed(FIXED_NOW), coordinationKey);
    final var archiveB =
        new SnapshotArchive(gatedView.get(), InstantSource.fixed(FIXED_NOW), coordinationKey);
    final var snapshot =
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("000001.sst", "abc"), "c");

    // when - both archives upload the same snapshot concurrently
    final var pool = Executors.newSingleThreadExecutor();
    final var secondFuture =
        new FutureTask<>(() -> archiveB.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID)));
    final var secondCaller = new Thread(secondFuture, "second-view-snapshot-upload");
    try {
      final var firstFuture =
          pool.submit(() -> archiveA.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID)));
      assertThat(firstPutStarted.await(5, TimeUnit.SECONDS)).isTrue();
      secondCaller.start();
      awaitBlockedOnActiveOperation(secondCaller);
      releaseFirstPut.countDown();

      final UploadResult first = firstFuture.get(5, TimeUnit.SECONDS);
      final UploadResult second = secondFuture.get(5, TimeUnit.SECONDS);

      // then - the second archive waited for the first upload instead of copying the files again
      assertThat(filePuts.get()).isEqualTo(2);
      assertThat(second.alreadyPresent()).isTrue();
      assertThat(second.manifest()).isEqualTo(first.manifest());
    } finally {
      releaseFirstPut.countDown();
      pool.shutdownNow();
      secondCaller.interrupt();
      secondCaller.join(TimeUnit.SECONDS.toMillis(5));
    }
  }

  @Test
  void shouldKeepSharingCoordinatorForEqualKeyAfterOtherKeyInstancesAreCollected()
      throws Exception {
    // given - an upload is in flight on an archive whose equal-by-value coordination key is
    // referenced by nothing but that archive
    final var backing = new InMemoryObjectStore();
    final var firstPutStarted = new CountDownLatch(1);
    final var releaseFirstPut = new CountDownLatch(1);
    final var filePuts = new AtomicInteger();
    final ObjectStore gatedStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void putFile(final String key, final Path file) {
            filePuts.incrementAndGet();
            firstPutStarted.countDown();
            try {
              releaseFirstPut.await(5, TimeUnit.SECONDS);
            } catch (final InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            super.putFile(key, file);
          }
        };
    final var firstKeyRef = new AtomicReference<WeakReference<CoordinationKey>>();
    final var archiveA = archiveWithOwnKeyInstance(gatedStore, "equal-key", firstKeyRef);
    final var snapshot =
        createSnapshot("100-1-50-200-0", 100L, 1L, 50L, 40L, 45L, Map.of("000001.sst", "abc"), "c");

    final var pool = Executors.newSingleThreadExecutor();
    final var secondCaller =
        new Thread(
            () -> {
              // when - after a GC, a second archive with a distinct but equal key uploads too
              for (int i = 0; i < 10 && firstKeyRef.get().get() != null; i++) {
                System.gc();
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
              }
              new SnapshotArchive(
                      gatedStore, InstantSource.fixed(FIXED_NOW), new CoordinationKey("equal-key"))
                  .uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));
            },
            "equal-key-snapshot-upload");
    try {
      final var firstFuture =
          pool.submit(() -> archiveA.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID)));
      assertThat(firstPutStarted.await(5, TimeUnit.SECONDS)).isTrue();
      secondCaller.start();

      // then - the second archive waits for the active upload instead of uploading concurrently
      awaitBlockedOnActiveOperation(secondCaller);
      releaseFirstPut.countDown();
      firstFuture.get(5, TimeUnit.SECONDS);
      secondCaller.join(TimeUnit.SECONDS.toMillis(5));
      assertThat(filePuts.get()).isEqualTo(2);
      assertThat(firstKeyRef.get().get())
          .describedAs("the coordination key stays reachable through its archive")
          .isNotNull();
    } finally {
      releaseFirstPut.countDown();
      pool.shutdownNow();
      secondCaller.interrupt();
      secondCaller.join(TimeUnit.SECONDS.toMillis(5));
    }
  }

  /**
   * Creates the key inside this method so that, once it returns, only the archive can reference it.
   */
  private static SnapshotArchive archiveWithOwnKeyInstance(
      final ObjectStore store,
      final String keyValue,
      final AtomicReference<WeakReference<CoordinationKey>> keyRef) {
    final var key = new CoordinationKey(keyValue);
    keyRef.set(new WeakReference<>(key));
    return new SnapshotArchive(store, InstantSource.fixed(FIXED_NOW), key);
  }

  /**
   * Waits until {@code caller} is parked on the active operation's future inside {@link
   * SnapshotArchive}, so releasing the gate afterwards proves the caller joined or waited for that
   * operation instead of racing ahead of it.
   */
  private static void awaitBlockedOnActiveOperation(final Thread caller) {
    final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (!isBlockedOnActiveOperation(caller)) {
      if (System.nanoTime() - deadline > 0) {
        throw new AssertionError(
            "Expected " + caller.getName() + " to wait on the active snapshot operation");
      }
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
  }

  private static boolean isBlockedOnActiveOperation(final Thread caller) {
    if (caller.getState() != Thread.State.WAITING) {
      return false;
    }
    final var frames = Arrays.asList(caller.getStackTrace());
    return frames.stream()
            .anyMatch(frame -> frame.getClassName().equals(CompletableFuture.class.getName()))
        && frames.stream()
            .anyMatch(frame -> frame.getClassName().startsWith(SnapshotArchive.class.getName()));
  }

  private PersistedSnapshot createSnapshot(
      final String id,
      final long index,
      final long term,
      final long processedPosition,
      final long minExportedPosition,
      final long maxExportedPosition,
      final Map<String, String> files,
      final String checksumContent)
      throws IOException {
    return TestPersistedSnapshot.builder(tempDir, id, index, term)
        .positions(processedPosition, minExportedPosition, maxExportedPosition)
        .files(files)
        .checksum(checksumContent)
        .build();
  }

  private record CoordinationKey(String value) {}
}
