/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.storage.log;

import static io.camunda.zeebe.test.util.TestUtil.waitUntil;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.cluster.MemberId;
import io.atomix.raft.DeterministicSingleThreadContext;
import io.atomix.raft.impl.LogCompactor;
import io.atomix.raft.metrics.RaftLogMetrics;
import io.atomix.raft.metrics.RaftServiceMetrics;
import io.atomix.raft.snapshot.InMemorySnapshot;
import io.atomix.raft.snapshot.TestSnapshotStore;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.Journal;
import io.camunda.zeebe.util.CheckedRunnable;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOError;
import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import org.jmock.lib.concurrent.DeterministicScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

final class CoalescedFlusherTest {
  @AutoClose private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final DeterministicScheduler scheduler = new DeterministicScheduler();
  private final CoalescedFlusher flusher =
      new CoalescedFlusher(new DeterministicSingleThreadContext(scheduler, MemberId.from("test")));
  private final Journal journal = mock(Journal.class);
  private final AtomicLong flushedIndex = new AtomicLong();

  @BeforeEach
  void openJournal() {
    when(journal.isOpen()).thenReturn(true);
    when(journal.getLastFlushedIndex()).thenAnswer(ignored -> flushedIndex.get());
  }

  @AfterEach
  void closeFlusher() {
    flusher.close();
  }

  @Test
  void shouldSkipFlushForDurableIndex() throws FlushException {
    // given
    flushedIndex.set(5);

    // when
    final var covered = flusher.flush(journal, 5);

    // then
    assertThat(covered).isCompleted();
    assertThat(scheduler.isIdle()).isTrue();
    verify(journal, never()).flush();
  }

  @Test
  void shouldCompletePendingRequestsInOrderWithOneFlush() throws FlushException {
    // given
    final var completed = new ArrayList<Integer>();
    flusher.flush(journal, 6).thenRun(() -> completed.add(6));
    flusher.flush(journal, 7).thenRun(() -> completed.add(7));
    flusher.flush(journal, 8).thenRun(() -> completed.add(8));
    assertThat(completed).isEmpty();

    // when
    runFlushThrough(8);

    // then
    assertThat(completed).containsExactly(6, 7, 8);
    verify(journal).flush();
    assertThat(scheduler.isIdle()).isTrue();
  }

  @Test
  void shouldFlushAgainOnlyForUncoveredRequests() throws FlushException {
    // given
    final var first = flusher.flush(journal, 6);
    final var second = flusher.flush(journal, 8);
    final var delayedHeartbeat = flusher.flush(journal, 6);

    // when
    runFlushThrough(6);

    // then
    assertThat(first).isCompleted();
    assertThat(delayedHeartbeat).isCompleted();
    assertThat(second).isNotCompleted();
    runFlushThrough(8);
    assertThat(second).isCompleted();
    verify(journal, times(2)).flush();
    assertThat(scheduler.isIdle()).isTrue();
  }

  @Test
  void shouldAcceptAnotherRequestWhileTheForceIsBlocked() throws Exception {
    // given
    final var started = new CountDownLatch(1);
    final var resume = new CountDownLatch(1);
    blockForceThroughSix(started, resume);
    final var first = flusher.flush(journal, 6);
    final var worker = CompletableFuture.runAsync(scheduler::runNextPendingCommand);

    // when - submission must not wait for journal I/O
    final CompletableFuture<Void> second;
    try {
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
      second = flusher.flush(journal, 7);
      assertThat(first).isNotDone();
      assertThat(second).isNotDone();
    } finally {
      resume.countDown();
    }
    worker.get(5, TimeUnit.SECONDS);

    // then
    assertThat(first).isCompleted();
    assertThat(second).isNotDone();
    runFlushThrough(7);
    assertThat(second).isCompleted();
    verify(journal, times(2)).flush();
  }

  @Test
  void shouldDeferSnapshotCompactionUntilTheForceReleasesTheJournal() throws Exception {
    // given - a force holds the journal read lock, so deleteUntil would block the Raft thread
    final var raft = new DeterministicScheduler();
    final var context = new DeterministicSingleThreadContext(raft, MemberId.from("raft"));
    final var snapshots = new TestSnapshotStore(new AtomicReference<>());
    InMemorySnapshot.newPersistedSnapshot(0, 5L, 1, 30, snapshots);
    final var started = new CountDownLatch(1);
    final var resume = new CountDownLatch(1);
    blockForceThroughSix(started, resume);
    final var log = new RaftLog(journal, flusher, new RaftLogMetrics(registry));
    final var compactor =
        new LogCompactor(context, log, 1, new RaftServiceMetrics("1", registry), () -> true);
    final var pending = log.flush(6);
    final CompletableFuture<Void> next;
    final var worker = CompletableFuture.runAsync(scheduler::runNextPendingCommand);
    try {
      assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();

      // when - a heartbeat task behind the compaction can still run while disk is stalled
      compactor.compactFromSnapshots(snapshots);
      next = log.flush(7);
      final var heartbeat = CompletableFuture.runAsync(() -> {}, context);
      raft.runUntilIdle();
      assertThat(heartbeat).isCompleted();
      assertThat(compactor.getCompactableIndex()).isEqualTo(5);
      assertThat(pending).isNotDone();
      verify(journal, never()).deleteUntil(4);
    } finally {
      resume.countDown();
    }
    worker.get(5, TimeUnit.SECONDS);

    // then - even another request ahead of the queued retry must leave room for compaction
    final var later = log.flush(8);
    assertThat(pending).isCompleted();
    raft.runUntilIdle();
    verify(journal).deleteUntil(4);
    assertThat(next).isNotDone();
    assertThat(later).isNotDone();
    runFlushThrough(8);
    assertThat(next).isCompleted();
    assertThat(later).isCompleted();
    verify(journal, times(2)).flush();
  }

  @Test
  void shouldResumePendingFlushesEvenWhenEmergencyCompactionFails() throws Exception {
    // given
    final var raft = new DeterministicScheduler();
    final var context = new DeterministicSingleThreadContext(raft, MemberId.from("raft"));
    final var log = new RaftLog(journal, flusher, new RaftLogMetrics(registry));
    final var compactor =
        new LogCompactor(context, log, 1, new RaftServiceMetrics("1", registry), () -> true);
    final var failure = new IllegalStateException("compaction failed");
    when(journal.deleteUntil(0)).thenThrow(failure);
    log.flush(6);
    final var next = log.flush(7);
    final var reclaimed = compactor.compactIgnoringReplicationThreshold();

    // when
    runFlushThrough(6);
    assertThat(scheduler.isIdle()).isTrue();
    assertThatThrownBy(raft::runUntilIdle)
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining("compaction failed");

    // then
    assertThat(reclaimed.exceptionNow()).isSameAs(failure);
    runFlushThrough(7);
    assertThat(next).isCompleted();
  }

  private void blockForceThroughSix(final CountDownLatch started, final CountDownLatch resume)
      throws FlushException {
    doAnswer(
            invocation -> {
              started.countDown();
              assertThat(resume.await(5, TimeUnit.SECONDS)).isTrue();
              flushedIndex.set(6);
              return null;
            })
        .when(journal)
        .flush();
  }

  @Test
  void shouldNotAcknowledgeAReplacementWithTheForceForTheTruncatedEntry() throws Exception {
    // given - hold the completion monitor so the force can finish but not notify its waiters
    final var original = flusher.flush(journal, 6);
    final var worker = new FutureTask<>(CheckedRunnable.toCallable(() -> runFlushThrough(6)));
    final CompletableFuture<Void> replacement;
    synchronized (flusher) {
      final var thread = Thread.ofPlatform().start(worker);
      waitUntil(
          () ->
              worker.isDone()
                  || (flushedIndex.get() == 6 && thread.getState() == Thread.State.BLOCKED));
      assertThat(original).isNotDone();

      // when - truncate and reuse the index before the worker resumes
      flusher.onLogTruncation(5);
      flushedIndex.set(5);
      replacement = flusher.flush(journal, 6);
    }
    worker.get(5, TimeUnit.SECONDS);

    // then
    assertThat(original).isCompletedExceptionally();
    assertThat(replacement).isNotDone();
    runFlushThrough(6);
    assertThat(replacement).isCompleted();
    verify(journal, times(2)).flush();
  }

  @Test
  void shouldCompleteDurableRequestWithoutWaitingForFailingFlush() throws FlushException {
    // given
    flushedIndex.set(5);
    doThrow(new FlushException(new IOException())).when(journal).flush();
    final var pending = flusher.flush(journal, 6);

    // when
    final var covered = flusher.flush(journal, 5);

    // then
    assertThat(covered).isCompleted();
    assertThat(pending).isNotCompleted();
    scheduler.runNextPendingCommand();
    assertThat(pending).isCompletedExceptionally();
  }

  @ParameterizedTest
  @MethodSource("flushFailures")
  void shouldFailAllPendingRequestsAndAllowRetry(final Throwable failure) throws FlushException {
    // given
    doThrow(failure).when(journal).flush();
    final var first = flusher.flush(journal, 6);
    final var second = flusher.flush(journal, 7);

    // when
    if (failure instanceof Error) {
      assertThatThrownBy(scheduler::runNextPendingCommand).isSameAs(failure);
    } else {
      scheduler.runNextPendingCommand();
    }

    // then
    assertThat(first).hasFailedWithThrowableThat().isInstanceOf(FlushException.class);
    assertThat(second).hasFailedWithThrowableThat().isInstanceOf(FlushException.class);
    assertThat(scheduler.isIdle()).isTrue();
    final var retry = flusher.flush(journal, 7);
    runFlushThrough(7);
    assertThat(retry).isCompleted();
  }

  private static Stream<Throwable> flushFailures() {
    return Stream.of(
        new FlushException(new IOException()),
        new IllegalStateException("unexpected"),
        new IOError(new IOException()));
  }

  @Test
  void shouldFailPendingRequestsOnBothSidesOfTruncation() {
    // given
    final var below = flusher.flush(journal, 6);
    final var above = flusher.flush(journal, 8);

    // when
    flusher.onLogTruncation(7);

    // then
    assertThat(below).isCompletedExceptionally();
    assertThat(above).isCompletedExceptionally();
  }

  @Test
  void shouldFailPendingAndNewRequestsOnClose() {
    // given
    final var pending = flusher.flush(journal, 6);

    // when
    flusher.close();

    // then
    assertThat(pending).isCompletedExceptionally();
    assertThat(flusher.flush(journal, 6)).isCompletedExceptionally();
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, true"})
  void shouldFailWithoutRetryWhenJournalIsClosedOrEmpty(final boolean open, final boolean empty) {
    // given
    when(journal.isOpen()).thenReturn(open);
    when(journal.isEmpty()).thenReturn(empty);
    final var result = flusher.flush(journal, 6);

    // when
    scheduler.runNextPendingCommand();

    // then
    assertThat(result).isCompletedExceptionally();
    assertThat(scheduler.isIdle()).isTrue();
  }

  private void runFlushThrough(final long index) throws FlushException {
    doAnswer(
            invocation -> {
              flushedIndex.set(index);
              return null;
            })
        .when(journal)
        .flush();
    scheduler.runNextPendingCommand();
  }
}
