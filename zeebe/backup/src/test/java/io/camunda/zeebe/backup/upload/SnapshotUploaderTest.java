/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.snapshots.PersistedSnapshotStore;
import io.camunda.zeebe.snapshots.SnapshotException.SnapshotNotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SnapshotUploaderTest {

  private static final HistoryInfo HISTORY =
      new HistoryInfo("cluster", "tenant", UUID.randomUUID(), Instant.EPOCH);
  private static final LogId LOG_ID = new LogId("cluster", "tenant", 1);

  @TempDir Path tempDir;

  private final AtomicReference<Instant> now = new AtomicReference<>(Instant.EPOCH);
  private final InstantSource clock = now::get;
  private final InMemoryObjectStore backing = new InMemoryObjectStore();
  private final FaultyStore store = new FaultyStore(backing);
  private final ManualExecutor executor = new ManualExecutor();
  private final ManualRetries retries = new ManualRetries();
  private final AtomicReference<Optional<HistoryInfo>> history =
      new AtomicReference<>(Optional.of(HISTORY));
  private final AtomicBoolean policyAllows = new AtomicBoolean(true);
  private final SnapshotUploadMetrics metrics =
      new SnapshotUploadMetrics(new SimpleMeterRegistry(), clock);
  private final SnapshotUploader uploader = newUploader(executor);

  @Test
  void shouldReserveSnapshotUntilItIsArchived() {
    // given
    final var snapshot = snapshot(10);

    // when
    uploader.onNewSnapshot(snapshot);

    // then
    assertThat(snapshot.isReserved()).isTrue();
    executor.runAll();
    assertThat(isArchived(snapshot)).isTrue();
    assertThat(snapshot.isReserved()).isFalse();
    assertThat(uploader.lastArchivedSnapshot())
        .map(SnapshotManifest::snapshotId)
        .contains(snapshot.getId());
    assertThat(uploader.isHealthy()).isTrue();
    assertThat(metrics.uploadedSnapshotCount()).isOne();
  }

  @Test
  void shouldUploadLatestSnapshotOnceListenerIsRegistered() {
    // given - a bootstrap snapshot is only exposed as the store's latest snapshot
    final var snapshot = snapshot(10);
    final var snapshotStore = mock(PersistedSnapshotStore.class);
    when(snapshotStore.addSnapshotListener(any()))
        .thenReturn(CompletableActorFuture.completed(true));
    when(snapshotStore.getLatestSnapshot()).thenReturn(Optional.of(snapshot));

    // when
    uploader.start(snapshotStore).join();
    executor.runAll();

    // then
    assertThat(isArchived(snapshot)).isTrue();
    final var order = inOrder(snapshotStore);
    order.verify(snapshotStore).addSnapshotListener(uploader);
    order.verify(snapshotStore).getLatestSnapshot();
    verify(snapshotStore, never()).getAvailableSnapshots();

    // when
    uploader.closeAsync().join();

    // then
    verify(snapshotStore).removeSnapshotListener(uploader);
  }

  @Test
  void shouldUploadOnlyNewestSnapshotAndKeepOldestSupersededReservedUntilThen() {
    // given
    final var oldest = snapshot(10);
    final var middle = snapshot(20);
    final var newest = snapshot(30);

    // when - all arrive before the background slot runs
    uploader.onNewSnapshot(oldest);
    uploader.onNewSnapshot(middle);
    uploader.onNewSnapshot(newest);

    // then - only the oldest unarchived superseded snapshot stays reserved besides the newest
    assertThat(oldest.isReserved()).isTrue();
    assertThat(middle.isReserved()).isFalse();
    assertThat(newest.isReserved()).isTrue();

    // when
    executor.runAll();

    // then
    assertThat(isArchived(newest)).isTrue();
    assertThat(isArchived(oldest)).isFalse();
    assertThat(isArchived(middle)).isFalse();
    assertThat(List.of(oldest, middle, newest)).noneMatch(PersistedSnapshot::isReserved);
  }

  @Test
  void shouldRetryFailedUploadWithBackoffWhileKeepingSupersededSnapshotReserved() {
    // given
    store.failPutFile = true;
    final var older = snapshot(10);
    final var newer = snapshot(20);
    uploader.onNewSnapshot(older);
    executor.runAll();
    assertThat(older.isReserved()).isTrue();
    assertThat(uploader.isHealthy()).isFalse();
    assertThat(metrics.errorCount()).isOne();

    // when - a newer snapshot is attempted right away and fails as well
    uploader.onNewSnapshot(newer);
    executor.runAll();

    // then
    assertThat(retries.delays).containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2));
    assertThat(older.isReserved()).isTrue();
    assertThat(newer.isReserved()).isTrue();

    // when - the store recovers and the retry is due
    store.failPutFile = false;
    retries.fireAll();
    executor.runAll();

    // then
    assertThat(isArchived(newer)).isTrue();
    assertThat(isArchived(older)).isFalse();
    assertThat(older.isReserved()).isFalse();
    assertThat(newer.isReserved()).isFalse();
    assertThat(uploader.isHealthy()).isTrue();
  }

  @Test
  void shouldReportUnhealthyAndRetryWhileClusterHistoryIsUnavailable() {
    // given
    history.set(Optional.empty());
    final var snapshot = snapshot(10);

    // when
    uploader.onNewSnapshot(snapshot);
    executor.runAll();

    // then
    assertThat(isArchived(snapshot)).isFalse();
    assertThat(snapshot.isReserved()).isTrue();
    assertThat(uploader.isHealthy()).isFalse();
    assertThat(retries.delays).hasSize(1);

    // when
    history.set(Optional.of(HISTORY));
    retries.fireAll();
    executor.runAll();

    // then
    assertThat(isArchived(snapshot)).isTrue();
    assertThat(snapshot.isReserved()).isFalse();
    assertThat(uploader.isHealthy()).isTrue();
  }

  @Test
  void shouldAgeNewestArchivedSnapshotFromFirstAttempt() {
    // given
    store.failPutFile = true;
    uploader.onNewSnapshot(snapshot(10));
    executor.runAll();

    // when
    now.set(Instant.EPOCH.plusSeconds(30));

    // then - a broken upload is not reported as a fresh archive
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(30.0);

    // when
    store.failPutFile = false;
    retries.fireAll();
    executor.runAll();
    now.set(Instant.EPOCH.plusSeconds(40));

    // then
    assertThat(metrics.uploadedAgeSeconds()).isEqualTo(10.0);
  }

  @Test
  void shouldIgnoreOlderSnapshotsAndSnapshotsDeclinedByPolicy() {
    // given
    final var newer = snapshot(20);
    final var older = snapshot(10);
    final var declined = snapshot(30);
    uploader.onNewSnapshot(newer);

    // when
    uploader.onNewSnapshot(older);
    policyAllows.set(false);
    uploader.onNewSnapshot(declined);
    executor.runAll();

    // then
    assertThat(older.isReserved()).isFalse();
    assertThat(declined.isReserved()).isFalse();
    assertThat(isArchived(newer)).isTrue();
    assertThat(isArchived(older)).isFalse();
    assertThat(isArchived(declined)).isFalse();
  }

  @Test
  void shouldUploadNowRegardlessOfPolicy() {
    // given
    policyAllows.set(false);
    final var snapshot = snapshot(10);

    // when
    final var upload = uploader.uploadNow(snapshot);

    // then
    assertThat(snapshot.isReserved()).isTrue();
    executor.runAll();
    assertThat(upload).isCompletedWithValueMatching(m -> m.snapshotId().equals(snapshot.getId()));
    assertThat(uploader.lastArchivedSnapshot()).isEqualTo(Optional.of(upload.join()));
    assertThat(snapshot.isReserved()).isFalse();
  }

  @Test
  void shouldJoinRunningUploadOfSameSnapshot() {
    // given
    final var snapshot = snapshot(10);
    final var first = uploader.uploadNow(snapshot);
    final var second = uploader.uploadNow(snapshot);
    uploader.onNewSnapshot(snapshot);

    // when - the background slot runs before the on-demand upload and joins it without blocking
    executor.runLast();
    assertThat(executor.tasks).hasSize(1);
    executor.runAll();

    // then
    assertThat(first).isCompleted();
    assertThat(second.join()).isEqualTo(first.join());
    assertThat(store.putFiles).hasValue(snapshot.files().size());
    assertThat(snapshot.isReserved()).isFalse();
    assertThat(uploader.isHealthy()).isTrue();
  }

  @Test
  void shouldFailUploadNowOfDeletedSnapshot() {
    // given
    final var snapshot = snapshot(10);
    snapshot.markDeleted();

    // when
    final var upload = uploader.uploadNow(snapshot);

    // then
    assertThat(upload)
        .failsWithin(Duration.ZERO)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(SnapshotNotFoundException.class);
    assertThat(executor.tasks).isEmpty();
  }

  @Test
  void shouldReleaseEveryReservationOnClose() {
    // given - a failed snapshot retained for the pending newer one, whose upload did not start
    store.failPutFile = true;
    final var older = snapshot(10);
    final var newer = snapshot(20);
    uploader.onNewSnapshot(older);
    executor.runAll();
    uploader.onNewSnapshot(newer);

    // when
    final var closed = uploader.closeAsync();

    // then - closing waits for the queued task
    assertThat(older.isReserved()).isFalse();
    assertThat(newer.isReserved()).isFalse();
    assertThat(closed).isNotDone();
    executor.runAll();
    assertThat(closed).isCompleted();
    assertThat(store.putFiles).hasValue(1);

    // when
    final var later = snapshot(30);
    uploader.onNewSnapshot(later);
    retries.fireAll();

    // then
    assertThat(later.isReserved()).isFalse();
    assertThat(executor.tasks).isEmpty();
    assertThat(uploader.uploadNow(later)).isCompletedExceptionally();
  }

  @Test
  void shouldInterruptRunningUploadOnClose() throws Exception {
    // given
    final var snapshot = snapshot(10);
    store.blockPutFile = true;
    try (final var threads = Executors.newVirtualThreadPerTaskExecutor()) {
      try {
        final var blockingUploader = newUploader(threads);
        final var upload = blockingUploader.uploadNow(snapshot);
        store.blocked.await();

        // when
        blockingUploader.closeAsync().get(30, TimeUnit.SECONDS);

        // then
        assertThat(upload).isCompletedExceptionally();
        assertThat(snapshot.isReserved()).isFalse();
        assertThat(isArchived(snapshot)).isFalse();
      } finally {
        // a regression that leaves the upload blocked must fail this test rather than hang close()
        threads.shutdownNow();
      }
    }
  }

  private SnapshotUploader newUploader(final Executor uploadExecutor) {
    return new SnapshotUploader(
        LOG_ID.partitionId(),
        new SnapshotArchive(store, clock),
        history::get,
        BackupFormatGate.alwaysNewLayout(),
        (snapshot, lastUploadedAt, instant) -> policyAllows.get(),
        uploadExecutor,
        clock,
        metrics,
        retries,
        new OutageBackoff(Duration.ofSeconds(1), Duration.ofMinutes(1)));
  }

  private TestPersistedSnapshot snapshot(final long index) {
    return TestPersistedSnapshot.create(tempDir, index);
  }

  private boolean isArchived(final PersistedSnapshot snapshot) {
    return backing.get(LOG_ID.snapshotManifestKey(snapshot.getId())).isPresent();
  }

  /** Fails or blocks file uploads on demand; a blocked upload ends once it is interrupted. */
  private static final class FaultyStore extends ForwardingObjectStore {
    private final AtomicInteger putFiles = new AtomicInteger();
    private final CountDownLatch blocked = new CountDownLatch(1);
    private volatile boolean failPutFile;
    private volatile boolean blockPutFile;

    private FaultyStore(final InMemoryObjectStore delegate) {
      super(delegate);
    }

    @Override
    public void putFile(final String key, final Path file) {
      putFiles.incrementAndGet();
      if (failPutFile) {
        throw new UncheckedIOException(new IOException("injected failure"));
      }
      if (blockPutFile) {
        blocked.countDown();
        try {
          new CountDownLatch(1).await();
        } catch (final InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new UncheckedIOException(new InterruptedIOException("interrupted"));
        }
      }
      super.putFile(key, file);
    }
  }

  /** Runs submitted tasks only when the test asks, in submission order unless stated otherwise. */
  private static final class ManualExecutor implements Executor {
    private final Deque<Runnable> tasks = new ArrayDeque<>();

    @Override
    public synchronized void execute(final Runnable task) {
      tasks.add(task);
    }

    void runAll() {
      Runnable task;
      while ((task = poll(true)) != null) {
        task.run();
      }
    }

    void runLast() {
      Objects.requireNonNull(poll(false), "task").run();
    }

    private synchronized @Nullable Runnable poll(final boolean first) {
      return first ? tasks.pollFirst() : tasks.pollLast();
    }
  }

  /** Records retry delays and runs the retries only when the test asks. */
  private static final class ManualRetries implements BiConsumer<Duration, Runnable> {
    private final List<Duration> delays = new ArrayList<>();
    private final List<Runnable> due = new ArrayList<>();

    @Override
    public synchronized void accept(final Duration delay, final Runnable task) {
      delays.add(delay);
      due.add(task);
    }

    void fireAll() {
      final List<Runnable> toRun;
      synchronized (this) {
        toRun = List.copyOf(due);
        due.clear();
      }
      toRun.forEach(Runnable::run);
    }
  }
}
