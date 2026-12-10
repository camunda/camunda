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
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import io.camunda.zeebe.snapshots.SnapshotFilesInfo;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import io.camunda.zeebe.snapshots.impl.FileBasedSnapshotStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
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
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

final class SnapshotUploaderTest {

  private static final int PARTITION_ID = 1;
  private static final LogId LOG_ID = new LogId("cluster-1", "default", PARTITION_ID);
  private static final UUID HISTORY_ID = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
  private static final Instant T0 = Instant.parse("2026-04-01T12:00:00Z");
  private static final HistorySupplier HISTORY =
      () -> Optional.of(new HistoryInfo("cluster-1", "default", HISTORY_ID, T0));

  @TempDir Path tempDir;

  @RegisterExtension
  private final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension(1, 1, null);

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
    assertThat(metrics.uploadedSnapshotCount()).isEqualTo(1.0);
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
  void shouldDeferAndRetryWhenHistoryBecomesAvailable() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var historyRef = new AtomicReference<Optional<HistoryInfo>>(Optional.empty());
    final var scheduledRetries = new ArrayList<Runnable>();
    final var scheduledDelays = new ArrayList<Duration>();
    final SnapshotUploader.RetryScheduler manualRetries =
        (delay, task) -> {
          scheduledDelays.add(delay);
          scheduledRetries.add(task);
          return () -> {};
        };
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            historyRef::get,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics,
            () -> {},
            manualRetries,
            Duration.ofSeconds(1),
            Duration.ofSeconds(10));
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when - history not yet available: candidate stays reserved and a retry is scheduled
    uploader.onNewSnapshot(snapshot);
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
    assertThat(snapshot.activeReservations()).isEqualTo(1);
    assertThat(metrics.errorCount()).isZero();
    assertThat(scheduledDelays).containsExactly(Duration.ofSeconds(1));

    // then - the deferral is not an error, but staleness grows while history stays unavailable
    clock.advance(Duration.ofSeconds(30));
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(30.0);

    // when - history becomes available and the scheduled retry runs (with no new snapshot)
    historyRef.set(Optional.of(new HistoryInfo("cluster-1", "default", HISTORY_ID, T0)));
    scheduledRetries.getFirst().run();

    // then - deferred snapshot uploads and releases its reservation
    assertThat(archive.getManifest(LOG_ID, "100-1-50-200-0")).isPresent();
    assertThat(snapshot.activeReservations()).isZero();
    assertThat(metrics.uploadedSnapshotCount()).isEqualTo(1.0);
  }

  @Test
  void shouldRetryAndUploadNewerPendingSnapshotWhenHistoryLookupThrows() throws Exception {
    // given - the first history lookup throws while a newer snapshot is enqueued mid-upload
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploaderRef = new AtomicReference<SnapshotUploader>();
    final var lookups = new AtomicInteger();
    final var older = createSnapshot("100-1-50-200-0", 100L, 1L);
    final var newer = createSnapshot("200-1-60-200-0", 200L, 1L);
    final HistorySupplier throwingOnce =
        () -> {
          if (lookups.getAndIncrement() == 0) {
            uploaderRef.get().onNewSnapshot(newer);
            throw new IllegalStateException("topology not readable");
          }
          return HISTORY.current();
        };
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            throwingOnce,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics,
            () -> {},
            (delay, task) -> () -> {},
            Duration.ofSeconds(1),
            Duration.ofSeconds(10));
    uploaderRef.set(uploader);

    // when
    uploader.onNewSnapshot(older);

    // then - the failure goes through the retry path, so the newer pending snapshot still uploads
    assertThat(metrics.errorCount()).isEqualTo(1.0);
    assertThat(archive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("200-1-60-200-0");
    assertThat(older.activeReservations()).isZero();
    assertThat(newer.activeReservations()).isZero();
  }

  @Test
  void shouldScheduleRetryWhenHistoryLookupThrows() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var historyFails = new AtomicBoolean(true);
    final var scheduledRetries = new ArrayList<Runnable>();
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            () -> {
              if (historyFails.get()) {
                throw new IllegalStateException("topology not readable");
              }
              return HISTORY.current();
            },
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics,
            () -> {},
            (delay, task) -> {
              scheduledRetries.add(task);
              return () -> {};
            },
            Duration.ofSeconds(1),
            Duration.ofSeconds(10));
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when - lookup throws: the candidate stays reserved and a retry is scheduled
    uploader.onNewSnapshot(snapshot);
    assertThat(metrics.errorCount()).isEqualTo(1.0);
    assertThat(snapshot.activeReservations()).isEqualTo(1);
    assertThat(scheduledRetries).hasSize(1);

    // when - lookup recovers and the retry runs
    historyFails.set(false);
    scheduledRetries.getFirst().run();

    // then
    assertThat(archive.getManifest(LOG_ID, "100-1-50-200-0")).isPresent();
    assertThat(snapshot.activeReservations()).isZero();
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
  void shouldIncreaseAgeGaugeRetainCandidateAndRetryWithBackoffOnFailure() throws Exception {
    // given
    final var fail = new AtomicBoolean(true);
    final ObjectStore flakyStore =
        new ForwardingObjectStore(new InMemoryObjectStore()) {
          @Override
          public void putFile(final String key, final Path file) {
            if (fail.get()) {
              throw new UncheckedIOException(new IOException("S3 unavailable"));
            }
            super.putFile(key, file);
          }
        };
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(flakyStore, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var scheduledRetries = new ArrayList<Runnable>();
    final var scheduledDelays = new ArrayList<Duration>();
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics,
            () -> {},
            (delay, task) -> {
              scheduledDelays.add(delay);
              scheduledRetries.add(task);
              return () -> {};
            },
            Duration.ofSeconds(1),
            Duration.ofSeconds(4));
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);

    // when - first attempt fails, candidate stays reserved for retry
    uploader.onNewSnapshot(snapshot);
    clock.advance(Duration.ofSeconds(45));
    assertThat(metrics.errorCount()).isEqualTo(1.0);
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(45.0);
    assertThat(snapshot.activeReservations()).isEqualTo(1);
    assertThat(scheduledDelays).containsExactly(Duration.ofSeconds(1));

    // second attempt still fails -> backoff doubles
    scheduledRetries.get(0).run();
    assertThat(metrics.errorCount()).isEqualTo(2.0);
    assertThat(scheduledDelays).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2));
    assertThat(snapshot.activeReservations()).isEqualTo(1);

    // store recovers -> retry uploads without needing a new snapshot notification
    fail.set(false);
    scheduledRetries.get(1).run();
    assertThat(archive.getManifest(LOG_ID, "100-1-50-200-0")).isPresent();
    assertThat(snapshot.activeReservations()).isZero();
    assertThat(metrics.uploadedSnapshotCount()).isEqualTo(1.0);
  }

  @Test
  void shouldStopUploadsWithoutRetryWhenObjectStoreIsUnsupported() throws Exception {
    // given - a backup store that cannot expose an object store for snapshots
    final var attempts = new AtomicInteger();
    final ObjectStore unsupportedStore =
        new ForwardingObjectStore(new InMemoryObjectStore()) {
          @Override
          public Optional<byte[]> get(final String key) {
            attempts.incrementAndGet();
            throw new UnsupportedOperationException("no object store");
          }
        };
    final var clock = new MutableClock(T0);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var scheduledRetries = new ArrayList<Runnable>();
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            new SnapshotArchive(unsupportedStore, clock),
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics,
            () -> {},
            (delay, task) -> {
              scheduledRetries.add(task);
              return () -> {};
            },
            Duration.ofSeconds(1),
            Duration.ofSeconds(4));
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);
    final var newerSnapshot = createSnapshot("200-1-60-200-0", 200L, 1L);

    // when
    uploader.onNewSnapshot(snapshot);
    uploader.onNewSnapshot(newerSnapshot);

    // then - the first attempt releases its reservation without scheduling a retry or counting an
    // outage error, and later snapshots are no longer reserved or uploaded
    assertThat(attempts).hasValue(1);
    assertThat(scheduledRetries).isEmpty();
    assertThat(snapshot.activeReservations()).isZero();
    assertThat(newerSnapshot.reserveCount()).isZero();
    assertThat(metrics.errorCount()).isZero();
    assertThat(uploader.closeAsync()).succeedsWithin(Duration.ofSeconds(5));
  }

  @Test
  void shouldUseManifestTimestampOverNewerFailureFallbackWhenObservingExistingSnapshot()
      throws Exception {
    // given - snapshot was archived at T0, then a later failure occurs at T0 + 100s on a fresh
    // leader before observing the already-archived snapshot
    final var store = new InMemoryObjectStore();
    final var archiveAtT0 = new SnapshotArchive(store, InstantSource.fixed(T0));
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);
    final UploadResult archived =
        archiveAtT0.uploadIfAbsent(LOG_ID, snapshot, Optional.of(HISTORY_ID));

    final var clock = new MutableClock(T0.plusSeconds(100));
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);

    // when - record error at T0 + 100s, advance to T0 + 120s, then observe manifest from T0
    metrics.recordError();
    clock.advance(Duration.ofSeconds(20));
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(20.0);
    metrics.recordNewestUploadedAt(archived.manifest().uploadedAt());

    // then - age reflects actual manifest uploadedAt (120s ago), not failure fallback (20s ago)
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(120.0);
  }

  @Test
  void shouldRejectDelayedOlderReservationAfterNewerUploadAlreadyStarted() throws Exception {
    // given
    final var backing = new InMemoryObjectStore();
    final var newerStarted = new CountDownLatch(1);
    final var releaseNewer = new CountDownLatch(1);
    final ObjectStore gatedStore =
        new ForwardingObjectStore(backing) {
          @Override
          public void putFile(final String key, final Path file) {
            if (key.contains("200-1-")) {
              newerStarted.countDown();
              try {
                releaseNewer.await(5, TimeUnit.SECONDS);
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

    final var delayedOldFuture = new CompletableActorFuture<SnapshotReservation>();
    final var oldSnap =
        createSnapshotWithReservationFuture("100-1-50-100-0", 100L, 1L, delayedOldFuture);
    final var newSnap = createSnapshot("200-1-60-200-0", 200L, 1L);

    // when - snap 200 is dequeued and actively uploading (pending == null) when snap 100 reserves
    uploader.onNewSnapshot(oldSnap);
    uploader.onNewSnapshot(newSnap);
    assertThat(newerStarted.await(5, TimeUnit.SECONDS)).isTrue();

    final var oldReleased = new AtomicBoolean(false);
    delayedOldFuture.complete(
        () -> {
          oldReleased.set(true);
          return CompletableActorFuture.completed(null);
        });
    releaseNewer.countDown();
    uploader.closeAsync().get(5, TimeUnit.SECONDS);

    // then - snap 100 was rejected and never uploaded
    assertThat(oldReleased).isTrue();
    assertThat(archive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("200-1-60-200-0");
  }

  @Test
  void shouldOrderSameIndexAndTermCandidatesByProcessedAndExportedPositions() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var deferredTask = new AtomicReference<Runnable>();
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            deferredTask::set,
            clock,
            metrics);

    final var delayedOlderFuture = new CompletableActorFuture<SnapshotReservation>();
    final var olderProgress =
        createSnapshotWithProgress("100-1-50-40-0", 100L, 1L, 50L, 40L, delayedOlderFuture);
    final var newerProgress = createSnapshotWithProgress("100-1-80-75-0", 100L, 1L, 80L, 75L, null);

    // when - newer same-index/term snapshot enqueues first, then older delayed reservation arrives
    uploader.onNewSnapshot(olderProgress);
    uploader.onNewSnapshot(newerProgress);
    final var olderReleased = new AtomicBoolean(false);
    delayedOlderFuture.complete(
        () -> {
          olderReleased.set(true);
          return CompletableActorFuture.completed(null);
        });
    deferredTask.get().run();

    // then - newer processed/exported snapshot wins and older reservation is released
    assertThat(olderReleased).isTrue();
    assertThat(archive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("100-1-80-75-0");
  }

  @Test
  void shouldUploadLaterEqualProgressSnapshotWhoseIdSortsLower() throws Exception {
    // given - a forced snapshot keeps index, term, and positions; only the checksum suffix changes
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
    final var earlier = createSnapshot("100-1-100-95-9", 100L, 1L);
    final var later = createSnapshot("100-1-100-95-1", 100L, 1L);

    // when
    uploader.onNewSnapshot(earlier);
    clock.advance(Duration.ofSeconds(1));
    uploader.onNewSnapshot(later);

    // then - notification order decides what is uploaded; equal-progress snapshots are ranked by
    // their ID, independent of upload time, in the uploader and the archive alike
    assertThat(archive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("100-1-100-95-9", "100-1-100-95-1");
    assertThat(uploader.latestUploaded().orElseThrow().snapshotId()).isEqualTo("100-1-100-95-9");
    assertThat(earlier.activeReservations()).isZero();
    assertThat(later.activeReservations()).isZero();
  }

  @Test
  void shouldRejectDelayedReservationOfEarlierEqualProgressSnapshot() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var deferredTask = new AtomicReference<Runnable>();
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            deferredTask::set,
            clock,
            metrics);
    final var delayedEarlierFuture = new CompletableActorFuture<SnapshotReservation>();
    final var earlier =
        createSnapshotWithReservationFuture("100-1-100-95-9", 100L, 1L, delayedEarlierFuture);
    final var later = createSnapshot("100-1-100-95-1", 100L, 1L);

    // when - the later snapshot is accepted before the earlier one's reservation completes
    uploader.onNewSnapshot(earlier);
    uploader.onNewSnapshot(later);
    final var earlierReleased = new AtomicBoolean(false);
    delayedEarlierFuture.complete(
        () -> {
          earlierReleased.set(true);
          return CompletableActorFuture.completed(null);
        });
    deferredTask.get().run();

    // then - the earlier notification is rejected even though its ID sorts higher
    assertThat(earlierReleased).isTrue();
    assertThat(archive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("100-1-100-95-1");
  }

  @Test
  void shouldKeepNewerDrainWhenRetrySchedulingFailsAfterNewerSnapshotStarted() throws Exception {
    // given - the first upload is deferred, and a newer snapshot starts a drain while its retry is
    // being scheduled, before scheduling fails
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var historyRef = new AtomicReference<Optional<HistoryInfo>>(Optional.empty());
    final var queuedDrains = new ArrayList<Runnable>();
    final var uploaderRef = new AtomicReference<SnapshotUploader>();
    final var older = createSnapshot("100-1-50-200-0", 100L, 1L);
    final var newer = createSnapshot("200-1-60-200-0", 200L, 1L);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            historyRef::get,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            queuedDrains::add,
            clock,
            metrics,
            () -> {},
            (delay, task) -> {
              historyRef.set(Optional.of(new HistoryInfo("cluster-1", "default", HISTORY_ID, T0)));
              uploaderRef.get().onNewSnapshot(newer);
              throw new RejectedExecutionException("retry scheduler shut down");
            },
            Duration.ofSeconds(1),
            Duration.ofSeconds(10));
    uploaderRef.set(uploader);
    uploader.onNewSnapshot(older);

    // when
    queuedDrains.removeFirst().run();
    queuedDrains.removeFirst().run();

    // then - the failed retry did not discard the newer drain's pending snapshot
    assertThat(archive.listComplete(LOG_ID))
        .extracting(a -> a.manifest().snapshotId())
        .containsExactly("200-1-60-200-0");
    assertThat(older.activeReservations()).isZero();
    assertThat(newer.activeReservations()).isZero();
    assertThat(queuedDrains).isEmpty();
  }

  @Test
  void shouldNotRegressLatestUploadedForEqualIndexWithOlderTermOrId() throws Exception {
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

    final var newerTerm =
        archive.uploadIfAbsent(
            LOG_ID, createSnapshot("100-2-60-100-0", 100L, 2L), Optional.of(HISTORY_ID));
    final var olderTerm =
        archive.uploadIfAbsent(
            LOG_ID, createSnapshot("100-1-50-100-0", 100L, 1L), Optional.of(HISTORY_ID));

    // when
    uploader.recordUploadedExternally(newerTerm, Duration.ofMillis(10));
    uploader.recordUploadedExternally(olderTerm, Duration.ofMillis(10));

    // then
    assertThat(uploader.latestUploaded()).contains(newerTerm.manifest());
  }

  @Test
  void shouldAwaitDelayedReserveAndReleaseFuturesInCloseAsync() throws Exception {
    // given
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var onCloseCalled = new AtomicBoolean(false);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics,
            () -> onCloseCalled.set(true));

    final var reserveFuture = new CompletableActorFuture<SnapshotReservation>();
    final var releaseFuture = new CompletableActorFuture<Void>();
    final var snapshot =
        createSnapshotWithReservationFuture("100-1-50-100-0", 100L, 1L, reserveFuture);

    // when - close while reserve() is still pending
    uploader.onNewSnapshot(snapshot);
    final CompletableFuture<Void> closeFuture = uploader.closeAsync();
    assertThat(closeFuture).isNotDone();
    assertThat(onCloseCalled).isFalse();

    // reserve completes after close -> uploader triggers release(), still waits for releaseFuture
    reserveFuture.complete(() -> releaseFuture);
    assertThat(closeFuture).isNotDone();
    assertThat(onCloseCalled).isFalse();

    // release completes -> closeFuture and onClose now complete
    releaseFuture.complete(null);
    closeFuture.get(5, TimeUnit.SECONDS);
    assertThat(onCloseCalled).isTrue();
  }

  @Test
  void shouldNotCompleteConcurrentCloseAsyncBeforeOnCloseReturns() throws Exception {
    // given - onClose blocks until released
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var onCloseStarted = new CountDownLatch(1);
    final var releaseOnClose = new CountDownLatch(1);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics,
            () -> {
              onCloseStarted.countDown();
              releaseOnClose.await(5, TimeUnit.SECONDS);
            });
    final var firstClose = new CompletableFuture<CompletableFuture<Void>>();
    final var firstCloser = new Thread(() -> firstClose.complete(uploader.closeAsync()));

    try {
      // when - the first closeAsync() owns cleanup and blocks inside onClose
      firstCloser.start();
      assertThat(onCloseStarted.await(5, TimeUnit.SECONDS)).isTrue();
      final CompletableFuture<Void> secondClose = uploader.closeAsync();

      // then - the second caller does not observe completion while onClose is still running
      assertThat(secondClose).isNotDone();

      releaseOnClose.countDown();
      secondClose.get(5, TimeUnit.SECONDS);
      assertThat(firstClose.get(5, TimeUnit.SECONDS)).isSameAs(secondClose);
    } finally {
      releaseOnClose.countDown();
      firstCloser.join(TimeUnit.SECONDS.toMillis(5));
    }
  }

  @Test
  void shouldInterruptVirtualThreadUploadAndAwaitWorkerExitOnClose() throws Exception {
    // given - a virtual-thread-per-task executor whose upload keeps running after the interrupt
    // until the test lets it exit
    final var uploadStarted = new CountDownLatch(1);
    final var interruptObserved = new CountDownLatch(1);
    final var allowWorkerExit = new CountDownLatch(1);
    final var workerExited = new AtomicBoolean(false);
    final var workerWasVirtual = new AtomicBoolean(false);
    final ObjectStore blockingStore =
        new ForwardingObjectStore(new InMemoryObjectStore()) {
          @Override
          public void putFile(final String key, final Path file) {
            workerWasVirtual.set(Thread.currentThread().isVirtual());
            uploadStarted.countDown();
            try {
              new CountDownLatch(1).await();
            } catch (final InterruptedException e) {
              interruptObserved.countDown();
              awaitUninterruptibly(allowWorkerExit);
              workerExited.set(true);
              throw new UncheckedIOException(new IOException("interrupted", e));
            }
          }
        };
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(blockingStore, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var virtualThreads =
        Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("test-upload-", 0).factory());
    try {
      final var uploader =
          new SnapshotUploader(
              PARTITION_ID,
              archive,
              HISTORY,
              BackupFormatGate.alwaysNewLayout(),
              SnapshotUploadPolicy.uploadEverySnapshot(),
              virtualThreads,
              clock,
              metrics);
      final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);
      uploader.onNewSnapshot(snapshot);
      assertThat(uploadStarted.await(5, TimeUnit.SECONDS)).isTrue();

      // when
      final CompletableFuture<Void> closeFuture = uploader.closeAsync();

      // then - close interrupts the worker but waits for it to leave the upload
      assertThat(interruptObserved.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(closeFuture).isNotDone();
      assertThat(snapshot.activeReservations()).isOne();

      allowWorkerExit.countDown();
      closeFuture.get(5, TimeUnit.SECONDS);
      assertThat(workerExited).isTrue();
      assertThat(workerWasVirtual).isTrue();
      assertThat(snapshot.activeReservations()).isZero();
      assertThat(metrics.errorCount()).isZero();
    } finally {
      // a failed assertion must not leave the worker parked, or closing the executor would hang
      allowWorkerExit.countDown();
      virtualThreads.shutdownNow();
      assertThat(virtualThreads.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
    }
  }

  @Test
  void shouldNotInterruptReusedPoolThreadRunningUnrelatedTaskAfterUploadFinishes()
      throws Exception {
    // given - single-thread pool where an upload finishes and another task immediately runs on the
    // same thread while closeAsync() is called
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
            executor,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-100-0", 100L, 1L);
    uploader.onNewSnapshot(snapshot);

    // Wait for upload to finish and submit an unrelated blocking task on the exact same thread
    final var unrelatedStarted = new CountDownLatch(1);
    final var unrelatedInterrupted = new AtomicBoolean(false);
    final var releaseUnrelated = new CountDownLatch(1);
    final var unrelatedFuture =
        executor.submit(
            () -> {
              unrelatedStarted.countDown();
              try {
                releaseUnrelated.await(5, TimeUnit.SECONDS);
              } catch (final InterruptedException e) {
                unrelatedInterrupted.set(true);
                Thread.currentThread().interrupt();
              }
            });
    assertThat(unrelatedStarted.await(5, TimeUnit.SECONDS)).isTrue();

    // when - closeAsync runs while the unrelated task owns the reused thread
    uploader.closeAsync().get(5, TimeUnit.SECONDS);
    releaseUnrelated.countDown();
    unrelatedFuture.get(5, TimeUnit.SECONDS);

    // then
    assertThat(unrelatedInterrupted).isFalse();
  }

  @Test
  void shouldIncreaseAgeGaugeWhileFirstUploadStallsInHistoryLookup() throws Exception {
    // given - the first upload blocks in the history lookup and records no outcome yet
    final var lookupStarted = new CountDownLatch(1);
    final var releaseLookup = new CountDownLatch(1);
    final HistorySupplier stallingHistory =
        () -> {
          lookupStarted.countDown();
          try {
            releaseLookup.await(5, TimeUnit.SECONDS);
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          return HISTORY.current();
        };
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(new InMemoryObjectStore(), clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            stallingHistory,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            executor,
            clock,
            metrics);

    try {
      // when
      uploader.onNewSnapshot(createSnapshot("100-1-50-200-0", 100L, 1L));
      assertThat(lookupStarted.await(5, TimeUnit.SECONDS)).isTrue();
      clock.advance(Duration.ofSeconds(30));

      // then - the unfinished upload already shows up as staleness
      assertThat(metrics.uploadedAgeSeconds()).isEqualTo(30.0);
    } finally {
      releaseLookup.countDown();
      uploader.closeAsync().get(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldIncreaseAgeGaugeWhileAdmittedDrainNeverStarts() throws Exception {
    // given - the executor accepts the drain but never runs it
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(new InMemoryObjectStore(), clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var acceptedDrains = new ArrayList<Runnable>();
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            acceptedDrains::add,
            clock,
            metrics);

    // when
    uploader.onNewSnapshot(createSnapshot("100-1-50-200-0", 100L, 1L));
    clock.advance(Duration.ofSeconds(30));

    // then - the admitted snapshot shows up as staleness although no upload ever started
    assertThat(acceptedDrains).hasSize(1);
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(30.0);
  }

  @Test
  void shouldKeepAgeOfNewestSnapshotWhenOlderSnapshotIsRecordedExternallyLater() throws Exception {
    // given - the newer snapshot was archived at T0, the older one only 60s later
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
    final var newer =
        archive.uploadIfAbsent(
            LOG_ID, createSnapshot("200-1-60-200-0", 200L, 1L), Optional.of(HISTORY_ID));
    uploader.recordUploadedExternally(newer, Duration.ofMillis(10));
    clock.advance(Duration.ofSeconds(60));
    final var older =
        archive.uploadIfAbsent(
            LOG_ID, createSnapshot("100-1-50-100-0", 100L, 1L), Optional.of(HISTORY_ID));

    // when
    uploader.recordUploadedExternally(older, Duration.ofMillis(10));
    clock.advance(Duration.ofSeconds(10));

    // then - the age still follows the newest snapshot, but both transfers are counted
    assertThat(uploader.latestUploaded()).contains(newer.manifest());
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(70.0);
    assertThat(metrics.uploadedSnapshotCount()).isEqualTo(2.0);
    assertThat(metrics.uploadedByteCount())
        .isEqualTo((double) (newer.uploadedBytes() + older.uploadedBytes()));
  }

  @Test
  void shouldAgeByNewestSnapshotWhenItIsObservedAfterALaterArchivedOlderSnapshot()
      throws Exception {
    // given - the newer snapshot was archived at T0, the older one only 60s later
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var newer =
        archive.uploadIfAbsent(
            LOG_ID, createSnapshot("200-1-60-200-0", 200L, 1L), Optional.of(HISTORY_ID));
    clock.advance(Duration.ofSeconds(60));
    final var older =
        archive.uploadIfAbsent(
            LOG_ID, createSnapshot("100-1-50-100-0", 100L, 1L), Optional.of(HISTORY_ID));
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
    uploader.recordUploadedExternally(older, Duration.ofMillis(10));

    // when - a fresh uploader observes the newer snapshot only after the older one
    uploader.recordUploadedExternally(newer, Duration.ofMillis(10));
    clock.advance(Duration.ofSeconds(10));

    // then - the age follows the newest snapshot's archive time, not the older snapshot's
    assertThat(uploader.latestUploaded()).contains(newer.manifest());
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(70.0);
  }

  @Test
  void shouldKeepAgeOfNewestSnapshotWhenOlderSnapshotUploadsInBackgroundLater() throws Exception {
    // given - an on-demand upload archived the newer snapshot at T0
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
    final var newer =
        archive.uploadIfAbsent(
            LOG_ID, createSnapshot("200-1-60-200-0", 200L, 1L), Optional.of(HISTORY_ID));
    uploader.recordUploadedExternally(newer, Duration.ofMillis(10));
    clock.advance(Duration.ofSeconds(60));

    // when - the background uploader archives an older snapshot afterwards
    uploader.onNewSnapshot(createSnapshot("100-1-50-100-0", 100L, 1L));
    clock.advance(Duration.ofSeconds(10));

    // then - the age still follows the newest snapshot, but both transfers are counted
    assertThat(archive.getManifest(LOG_ID, "100-1-50-100-0")).isPresent();
    assertThat(uploader.latestUploaded()).contains(newer.manifest());
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(70.0);
    assertThat(metrics.uploadedSnapshotCount()).isEqualTo(2.0);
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
    final var scheduledRetries = new ArrayList<Runnable>();
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            Runnable::run,
            clock,
            metrics,
            () -> {},
            (delay, task) -> {
              scheduledRetries.add(task);
              return () -> {};
            },
            Duration.ofSeconds(1),
            Duration.ofSeconds(10));

    uploader.onNewSnapshot(createSnapshot("100-1-50-200-0", 100L, 1L));
    assertThat(scheduledRetries).hasSize(1);
    clock.advance(Duration.ofSeconds(120));
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(120.0);

    // when
    fail.set(false);
    uploader.onNewSnapshot(createSnapshot("200-1-60-300-0", 200L, 1L));
    clock.advance(Duration.ofSeconds(5));

    // then
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(5.0);
    assertThat(metrics.uploadedSnapshotCount()).isEqualTo(1.0);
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
  void shouldCloseWhenExecutorDiscardsAcceptedDrain() throws Exception {
    // given - the executor accepts the drain but never runs it, like shutdownNow() dropping it
    final var store = new InMemoryObjectStore();
    final var clock = new MutableClock(T0);
    final var archive = new SnapshotArchive(store, clock);
    final var metrics = new SnapshotUploadMetrics(meterRegistry, clock);
    final var acceptedDrains = new ArrayList<Runnable>();
    final var uploader =
        new SnapshotUploader(
            PARTITION_ID,
            archive,
            HISTORY,
            BackupFormatGate.alwaysNewLayout(),
            SnapshotUploadPolicy.uploadEverySnapshot(),
            acceptedDrains::add,
            clock,
            metrics);
    final var snapshot = createSnapshot("100-1-50-200-0", 100L, 1L);
    uploader.onNewSnapshot(snapshot);

    // when
    final var closed = uploader.closeAsync();

    // then - close does not wait for the never-started drain, which does nothing if it runs late
    assertThat(acceptedDrains).hasSize(1);
    assertThat(closed).isCompleted();
    assertThat(snapshot.activeReservations()).isZero();
    acceptedDrains.getFirst().run();
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
  }

  @Test
  void shouldCloseWhenSnapshotStoreActorClosesBeforeReserving() throws Exception {
    // given - a real snapshot whose store actor closes before it can run the reservation job
    final var snapshotStore =
        new FileBasedSnapshotStore(
            0,
            PARTITION_ID,
            tempDir.resolve("store"),
            snapshotPath -> SnapshotFilesInfo.none(),
            meterRegistry);
    actorScheduler.submitActor(snapshotStore).join();
    final var transientSnapshot =
        snapshotStore.newTransientSnapshot(100L, 1L, 50L, 40L, false).get();
    transientSnapshot
        .take(
            path -> {
              try {
                Files.createDirectories(path);
                Files.writeString(path.resolve("000001.sst"), "sst");
              } catch (final IOException e) {
                throw new UncheckedIOException(e);
              }
            })
        .join();
    final var snapshot = transientSnapshot.persist().join();
    snapshotStore.closeAsync().join();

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

    // when
    uploader.onNewSnapshot(snapshot);

    // then - the failed reservation does not keep close waiting for its callback
    assertThat(uploader.closeAsync()).succeedsWithin(Duration.ofSeconds(5));
    assertThat(archive.listComplete(LOG_ID)).isEmpty();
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
    assertThat(metrics.uploadedSnapshotCount()).isEqualTo(1.0);
  }

  private static void awaitUninterruptibly(final CountDownLatch latch) {
    boolean interrupted = false;
    while (true) {
      try {
        if (latch.await(5, TimeUnit.SECONDS)) {
          break;
        }
        throw new IllegalStateException("Timed out waiting for test latch");
      } catch (final InterruptedException e) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  private TestPersistedSnapshot createSnapshot(final String id, final long index, final long term)
      throws IOException {
    return TestPersistedSnapshot.builder(tempDir, id, index, term).build();
  }

  private TestPersistedSnapshot createSnapshotWithReservationFuture(
      final String id,
      final long index,
      final long term,
      final CompletableActorFuture<SnapshotReservation> reservationFuture)
      throws IOException {
    return TestPersistedSnapshot.builder(tempDir, id, index, term)
        .reservationFuture(reservationFuture)
        .build();
  }

  private TestPersistedSnapshot createSnapshotWithProgress(
      final String id,
      final long index,
      final long term,
      final long processedPosition,
      final long exportedPosition,
      final @Nullable CompletableActorFuture<SnapshotReservation> reservationFuture)
      throws IOException {
    return TestPersistedSnapshot.builder(tempDir, id, index, term)
        .positions(processedPosition, exportedPosition, exportedPosition)
        .reservationFuture(reservationFuture)
        .build();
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
}
