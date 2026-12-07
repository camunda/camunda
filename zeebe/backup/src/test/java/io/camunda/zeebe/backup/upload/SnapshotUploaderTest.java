/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.SnapshotArchive.UploadResult;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.snapshots.ImmutableChecksumsSFV;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.SnapshotChunkReader;
import io.camunda.zeebe.snapshots.SnapshotId;
import io.camunda.zeebe.snapshots.SnapshotMetadata;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SnapshotUploaderTest {

  private static final int PARTITION_ID = 1;
  private static final LogId LOG_ID = new LogId("cluster-1", "default", PARTITION_ID);
  private static final UUID HISTORY_ID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  private static final Instant T0 = Instant.parse("2026-04-01T12:00:00Z");
  private static final HistorySupplier HISTORY =
      () -> Optional.of(new HistoryInfo("cluster-1", "default", HISTORY_ID, T0));

  @TempDir Path tempDir;

  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final ExecutorService executor = Executors.newSingleThreadExecutor();

  @AfterEach
  void tearDown() {
    executor.shutdownNow();
    meterRegistry.close();
  }

  @Test
  void shouldUploadSnapshotInBackgroundWhenNewLayoutEnabled() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when
    uploader.onNewSnapshot(snapshot);

    // then
    assertThat(archive.getManifest(LOG_ID, "100-1-50-200-0")).isPresent();
    assertThat(uploader.latestUploaded()).isPresent();
    assertThat(uploader.latestUploaded().get().snapshotId()).isEqualTo("100-1-50-200-0");
    assertThat(uploader.lastUploadedAt()).contains(T0);
    assertThat(snapshot.activeReservations()).isZero();
    assertThat(metrics.uploadedObjectCount()).isEqualTo(1.0);
    assertThat(metrics.uploadedByteCount()).isPositive();
    assertThat(metrics.errorCount()).isZero();
  }

  @Test
  void shouldSkipUploadWhenFormatGateDisabled() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysLegacy(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when
    uploader.onNewSnapshot(snapshot);

    // then
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
    assertThat(snapshot.reserveCount()).isZero();
  }

  @Test
  void shouldSkipUploadWhenPolicyReturnsFalse() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            (snapshot, last, now) -> false,
            Runnable::run,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when
    uploader.onNewSnapshot(snapshot);

    // then
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
    assertThat(snapshot.reserveCount()).isZero();
  }

  @Test
  void shouldDeferGracefullyWhenHistoryNotYetAvailable() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            Optional::empty,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when
    uploader.onNewSnapshot(snapshot);

    // then
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
    assertThat(snapshot.activeReservations()).isZero();
    assertThat(metrics.errorCount()).isZero();
  }

  @Test
  void shouldCoalescePendingSnapshotsKeepingNewestAndReleasingSuperseded() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final var firstStarted = new CountDownLatch(1);
    final var releaseFirst = new CountDownLatch(1);
    final ObjectStore gatedStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void putFile(final String key, final Path file) {
            if (key.contains("100-1-")) {
              firstStarted.countDown();
              try {
                releaseFirst.await(5, TimeUnit.SECONDS);
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            super.putFile(key, file);
          }
        };
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(gatedStore, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            executor,
            clock,
            metrics);

    final var snap1 = createSnapshot("100-1-50-100-0", 100L, 1L);
    final var snap2 = createSnapshot("200-1-60-200-0", 200L, 1L);
    final var snap3 = createSnapshot("300-1-70-300-0", 300L, 1L);

    // when
    uploader.onNewSnapshot(snap1);
    assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
    uploader.onNewSnapshot(snap2);
    uploader.onNewSnapshot(snap3);

    // snap2 was superseded immediately while snap1 was still running
    assertThat(snap2.activeReservations()).isZero();

    releaseFirst.countDown();
    uploader.closeAsync().get(5, TimeUnit.SECONDS);

    // then - drain exited after close; re-verify without premature close by waiting for completion
    assertThat(snap1.activeReservations()).isZero();
    assertThat(snap2.activeReservations()).isZero();
    assertThat(snap3.activeReservations()).isZero();
    assertThat(archive.getManifest(LOG_ID, "200-1-60-200-0")).isEmpty();
  }

  @Test
  void shouldUploadCoalescedNewestSnapshotAfterInFlightCompletes() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final var firstStarted = new CountDownLatch(1);
    final var releaseFirst = new CountDownLatch(1);
    final var thirdFinished = new CountDownLatch(1);
    final ObjectStore gatedStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void putFile(final String key, final Path file) {
            if (key.contains("100-1-")) {
              firstStarted.countDown();
              try {
                releaseFirst.await(5, TimeUnit.SECONDS);
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
              }
            }
            super.putFile(key, file);
          }

          @Override
          public void put(final String key, final byte[] data) {
            super.put(key, data);
            if (key.equals(LOG_ID.snapshotManifestKey("300-1-70-300-0"))) {
              thirdFinished.countDown();
            }
          }
        };
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(gatedStore, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            executor,
            clock,
            metrics);

    final var snap1 = createSnapshot("100-1-50-100-0", 100L, 1L);
    final var snap2 = createSnapshot("200-1-60-200-0", 200L, 1L);
    final var snap3 = createSnapshot("300-1-70-300-0", 300L, 1L);

    // when
    uploader.onNewSnapshot(snap1);
    assertThat(firstStarted.await(5, TimeUnit.SECONDS)).isTrue();
    uploader.onNewSnapshot(snap2);
    uploader.onNewSnapshot(snap3);
    releaseFirst.countDown();

    // then
    assertThat(thirdFinished.await(5, TimeUnit.SECONDS)).isTrue();
    uploader.closeAsync().get(5, TimeUnit.SECONDS);
    assertThat(archive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("300-1-70-300-0", "100-1-50-100-0");
    assertThat(snap1.activeReservations()).isZero();
    assertThat(snap2.activeReservations()).isZero();
    assertThat(snap3.activeReservations()).isZero();
  }

  @Test
  void shouldKeepNewerPendingSnapshotWhenOlderReservationCompletesLate() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var deferredTasks = new AtomicReference<Runnable>();
    final Executor manualExecutor = deferredTasks::set;
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            manualExecutor,
            clock,
            metrics);

    final var delayedOldFuture = new CompletableActorFuture<SnapshotReservation>();
    final var oldSnap =
        createSnapshotWithReservationFuture("100-1-50-100-0", 100L, 1L, delayedOldFuture);
    final var newSnap = createSnapshot("200-1-60-200-0", 200L, 1L);

    // when
    uploader.onNewSnapshot(oldSnap);
    uploader.onNewSnapshot(newSnap);
    // Old snapshot's reservation arrives late after newer snapshot is already queued
    final var oldReleased = new AtomicBoolean(false);
    delayedOldFuture.complete(
        () -> {
          oldReleased.set(true);
          return CompletableActorFuture.completed(null);
        });
    deferredTasks.get().run();

    // then
    assertThat(oldReleased).isTrue();
    assertThat(archive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("200-1-60-200-0");
  }

  @Test
  void shouldIncreaseAgeGaugeAndErrorCounterWhenUploadsFail() throws Exception {
    // given
    final ObjectStore failingStore =
        new ForwardingObjectStore(new InMemoryObjectStore()) {
          @Override
          public void putFile(final String key, final Path file) {
            throw new UncheckedIOException(new IOException("S3 unavailable"));
          }
        };
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(failingStore, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when
    uploader.onNewSnapshot(snapshot);
    clock.advance(Duration.ofSeconds(45));

    // then
    assertThat(metrics.errorCount()).isEqualTo(1.0);
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(45.0);
    assertThat(snapshot.activeReservations()).isZero();
  }

  @Test
  void shouldResetAgeGaugeAfterSuccessfulUpload() throws Exception {
    // given
    final var fail = new AtomicBoolean(true);
    final ObjectStore flakyStore =
        new ForwardingObjectStore(new InMemoryObjectStore()) {
          @Override
          public void putFile(final String key, final Path file) {
            if (fail.get()) {
              throw new UncheckedIOException(new IOException("temporary outage"));
            }
            super.putFile(key, file);
          }
        };
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(flakyStore, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics);

    uploader.onNewSnapshot(createSnapshot("100-1-50-200-0", 100L, 1L));
    clock.advance(Duration.ofSeconds(120));
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(120.0);

    // when
    fail.set(false);
    uploader.onNewSnapshot(createSnapshot("200-1-60-300-0", 200L, 1L));
    clock.advance(Duration.ofSeconds(5));

    // then
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(5.0);
    assertThat(metrics.uploadedObjectCount()).isEqualTo(1.0);
  }

  @Test
  void shouldDrainActiveUploadAndClearInterruptFlagOnCloseAsync() throws Exception {
    // given
    final var uploadStarted = new CountDownLatch(1);
    final var interruptedDuringUpload = new AtomicBoolean(false);
    final ObjectStore blockingStore =
        new ForwardingObjectStore(new InMemoryObjectStore()) {
          @Override
          public void putFile(final String key, final Path file) {
            uploadStarted.countDown();
            try {
              new CountDownLatch(1).await();
            } catch (final InterruptedException e) {
              interruptedDuringUpload.set(true);
              Thread.currentThread().interrupt();
              throw new UncheckedIOException(new IOException("interrupted", e));
            }
          }
        };
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(blockingStore, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            executor,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when
    uploader.onNewSnapshot(snapshot);
    assertThat(uploadStarted.await(5, TimeUnit.SECONDS)).isTrue();
    final CompletableFuture<Void> closeFuture = uploader.closeAsync();
    closeFuture.get(5, TimeUnit.SECONDS);

    // Verify the shared worker thread did NOT retain a stale interrupt flag
    final boolean interruptFlagAfterTask =
        executor.submit(() -> Thread.currentThread().isInterrupted()).get(5, TimeUnit.SECONDS);

    // then
    assertThat(interruptedDuringUpload).isTrue();
    assertThat(interruptFlagAfterTask).isFalse();
    assertThat(snapshot.activeReservations()).isZero();
    assertThat(metrics.errorCount()).isZero();
  }

  @Test
  void shouldReleaseReservationWhenExecutorRejectsTask() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final Executor rejectingExecutor =
        command -> {
          throw new RejectedExecutionException("pool shutting down");
        };
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            rejectingExecutor,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when
    uploader.onNewSnapshot(snapshot);

    // then
    assertThat(snapshot.activeReservations()).isZero();
    assertThat(uploader.closeAsync()).isCompleted();
  }

  @Test
  void shouldUpdateStateAndMetricsWhenSnapshotUploadedExternally() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);
    final UploadResult result = archive.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));

    // when
    uploader.recordUploadedExternally(result, Duration.ofMillis(25));
    clock.advance(Duration.ofSeconds(10));

    // then
    assertThat(uploader.latestUploaded()).contains(result.manifest());
    assertThat(uploader.lastUploadedAt()).contains(T0);
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(10.0);
    assertThat(metrics.uploadedObjectCount()).isEqualTo(1.0);
  }

  private StubSnapshot createSnapshot(final String id, final long index, final long term)
      throws IOException {
    return createSnapshotWithReservationFuture(id, index, term, null);
  }

  private StubSnapshot createSnapshotWithReservationFuture(
      final String id,
      final long index,
      final long term,
      final CompletableActorFuture<SnapshotReservation> customFuture)
      throws IOException {
    final Path dir = Files.createDirectories(tempDir.resolve("snap-" + id));
    Files.writeString(dir.resolve("000001.sst"), "payload-" + id, StandardCharsets.UTF_8);
    final Path checksumPath = tempDir.resolve(id + ".checksum");
    Files.writeString(checksumPath, "chk-" + id, StandardCharsets.UTF_8);
    return new StubSnapshot(
        id,
        index,
        term,
        dir,
        checksumPath,
        new StubMetadata(1, index, index - 5, index - 1, index),
        customFuture);
  }

  private record StubMetadata(
      int version,
      long processedPosition,
      long minExportedPosition,
      long maxExportedPosition,
      long lastFollowupEventPosition)
      implements SnapshotMetadata {

    @Override
    public boolean isBootstrap() {
      return false;
    }

    @Override
    public long totalSizeBytes() {
      return 0L;
    }
  }

  private static final class MutableClock implements InstantSource {
    private Instant now;

    private MutableClock(final Instant initial) {
      now = initial;
    }

    void advance(final Duration delta) {
      now = now.plus(delta);
    }

    @Override
    public Instant instant() {
      return now;
    }
  }

  private static final class StubSnapshot implements PersistedSnapshot {
    private final String id;
    private final long index;
    private final long term;
    private final Path path;
    private final Path checksumPath;
    private final SnapshotMetadata metadata;
    private final CompletableActorFuture<SnapshotReservation> customFuture;
    private final AtomicInteger reserveCount = new AtomicInteger();
    private final AtomicInteger activeReservations = new AtomicInteger();

    private StubSnapshot(
        final String id,
        final long index,
        final long term,
        final Path path,
        final Path checksumPath,
        final SnapshotMetadata metadata,
        final CompletableActorFuture<SnapshotReservation> customFuture) {
      this.id = id;
      this.index = index;
      this.term = term;
      this.path = path;
      this.checksumPath = checksumPath;
      this.metadata = metadata;
      this.customFuture = customFuture;
    }

    int reserveCount() {
      return reserveCount.get();
    }

    int activeReservations() {
      return activeReservations.get();
    }

    @Override
    public int version() {
      return metadata.version();
    }

    @Override
    public SnapshotId snapshotId() {
      throw new UnsupportedOperationException();
    }

    @Override
    public long getIndex() {
      return index;
    }

    @Override
    public long getTerm() {
      return term;
    }

    @Override
    public SnapshotChunkReader newChunkReader() {
      throw new UnsupportedOperationException();
    }

    @Override
    public Path getPath() {
      return path;
    }

    @Override
    public Path getChecksumPath() {
      return checksumPath;
    }

    @Override
    public long getCompactionBound() {
      return index;
    }

    @Override
    public String getId() {
      return id;
    }

    @Override
    public ImmutableChecksumsSFV getChecksums() {
      throw new UnsupportedOperationException();
    }

    @Override
    public SnapshotMetadata getMetadata() {
      return metadata;
    }

    @Override
    public long getTotalSizeInBytes() {
      return 0L;
    }

    @Override
    public ActorFuture<SnapshotReservation> reserve() {
      reserveCount.incrementAndGet();
      if (customFuture != null) {
        return customFuture;
      }
      activeReservations.incrementAndGet();
      return CompletableActorFuture.completed(
          () -> {
            activeReservations.decrementAndGet();
            return CompletableActorFuture.completed(null);
          });
    }

    @Override
    public boolean isReserved() {
      return activeReservations.get() > 0;
    }
  }
}
