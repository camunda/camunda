/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.raft.RaftApplicationEntryCommittedPositionListener;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.log.entry.ApplicationEntry;
import io.camunda.zeebe.journal.CorruptedJournalException;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

final class RaftCommitAwaiterTest {

  @Test
  void shouldWaitUntilCommittedPositionReachesCheckpointPosition() {
    // given
    final var commitIndex = new AtomicLong(10L);
    final var listenerRef = new AtomicReference<RaftApplicationEntryCommittedPositionListener>();
    final var emptyReader = committedReaderEndingAt(10L);

    final var awaiter =
        new RaftCommitAwaiter(
            commitIndex::get, () -> emptyReader, Runnable::run, listenerRef::set, ignored -> {});
    try {
      // when
      final var future = awaiter.awaitCommitIndexForPosition(100L);

      // then - still pending while commit is below 100
      assertThat(future.isDone()).isFalse();
      commitIndex.set(15L);
      listenerRef.get().onCommit(80L);
      assertThat(future.isDone()).isFalse();

      // when - commit advances to 100
      commitIndex.set(20L);
      listenerRef.get().onCommit(100L);

      // then
      assertThat(future.join()).isEqualTo(20L);
    } finally {
      awaiter.closeAsync();
    }
  }

  @Test
  void shouldResolveImmediatelyWhenPositionIsAlreadyCommittedInLog() {
    // given
    final var commitIndex = new AtomicLong(25L);
    final var reader = mock(RaftLogReader.class);
    final var entry = mock(IndexedRaftLogEntry.class);
    final var appEntry = mock(ApplicationEntry.class);
    when(reader.hasNext()).thenReturn(true, false);
    when(reader.next()).thenReturn(entry);
    when(entry.isApplicationEntry()).thenReturn(true);
    when(entry.getApplicationEntry()).thenReturn(appEntry);
    when(entry.index()).thenReturn(25L);
    when(appEntry.highestPosition()).thenReturn(105L);

    final var awaiter =
        new RaftCommitAwaiter(
            commitIndex::get, () -> reader, Runnable::run, ignored -> {}, ignored -> {});
    try {
      // when
      final var future = awaiter.awaitCommitIndexForPosition(100L);

      // then
      assertThat(future.isDone()).isTrue();
      assertThat(future.join()).isEqualTo(25L);
    } finally {
      awaiter.closeAsync();
    }
  }

  @Test
  void shouldProbeCommittedLogOnProbeExecutorInsteadOfCallingThread() {
    // given
    final var reader = committedReaderCovering(100L, 25L);
    final var openedReaders = new AtomicInteger();
    final var probes = new ArrayList<Runnable>();

    final var awaiter =
        new RaftCommitAwaiter(
            () -> 25L,
            () -> {
              openedReaders.incrementAndGet();
              return reader;
            },
            probes::add,
            ignored -> {},
            ignored -> {});
    try {
      // when
      final var future = awaiter.awaitCommitIndexForPosition(100L);

      // then - the calling thread neither reads the log nor completes the waiter
      assertThat(openedReaders).hasValue(0);
      assertThat(future).isNotDone();

      // when
      probes.getFirst().run();

      // then
      assertThat(future).isCompletedWithValue(25L);
    } finally {
      awaiter.closeAsync();
    }
  }

  @Test
  void shouldFailWaiterWhenCommittedLogIsCorrupted() {
    // given
    final var corruption = new CorruptedJournalException("checksum mismatch");
    final var reader = mock(RaftLogReader.class);
    when(reader.seekToAsqn(100L)).thenThrow(corruption);
    final var listenerRef = new AtomicReference<RaftApplicationEntryCommittedPositionListener>();

    final var awaiter =
        new RaftCommitAwaiter(
            () -> 25L, () -> reader, Runnable::run, listenerRef::set, ignored -> {});
    try {
      // when
      final var future = awaiter.awaitCommitIndexForPosition(100L);

      // then - the waiter fails instead of waiting for a commit it cannot prove
      assertThat(future).isCompletedExceptionally();
      listenerRef.get().onCommit(100L);
      assertThatThrownBy(future::join).hasCause(corruption);
    } finally {
      awaiter.closeAsync();
    }
  }

  @Test
  void shouldCompleteWaiterOnExecutorInsteadOfCommitListenerThread() {
    // given - the probe finds nothing, so the waiter waits for a commit notification
    final var emptyReader = committedReaderEndingAt(25L);
    final var listenerRef = new AtomicReference<RaftApplicationEntryCommittedPositionListener>();
    final var tasks = new ArrayDeque<Runnable>();

    final var awaiter =
        new RaftCommitAwaiter(
            () -> 25L, () -> emptyReader, tasks::add, listenerRef::set, ignored -> {});
    try {
      final var future = awaiter.awaitCommitIndexForPosition(100L);
      tasks.removeFirst().run();
      assertThat(future).isNotDone();

      // when - Raft notifies the commit on its own thread
      listenerRef.get().onCommit(100L);

      // then - the waiter's continuation does not run on the Raft thread
      assertThat(future).isNotDone();
      assertThat(tasks).hasSize(1);

      // when
      tasks.removeFirst().run();

      // then
      assertThat(future).isCompletedWithValue(25L);
    } finally {
      awaiter.closeAsync();
    }
  }

  @Test
  void shouldCompleteCloseOnlyOnceInFlightProbeExited() throws Exception {
    // given - a probe is reading the committed log when the awaiter closes
    final var probeReading = new CountDownLatch(1);
    final var continueReading = new CountDownLatch(1);
    final var readerClosed = new AtomicBoolean();
    final var reader = mock(RaftLogReader.class);
    when(reader.hasNext())
        .thenAnswer(
            invocation -> {
              probeReading.countDown();
              continueReading.await();
              return true;
            });
    when(reader.next()).thenReturn(mock(IndexedRaftLogEntry.class));
    Mockito.doAnswer(invocation -> readerClosed.getAndSet(true)).when(reader).close();
    final ExecutorService executor = Executors.newSingleThreadExecutor();
    try {
      final var awaiter =
          new RaftCommitAwaiter(() -> 5L, () -> reader, executor, ignored -> {}, ignored -> {});
      final var pending = awaiter.awaitCommitIndexForPosition(50L);
      assertThat(probeReading.await(5, TimeUnit.SECONDS)).isTrue();

      // when
      final var closed = awaiter.closeAsync();

      // then - the waiter is cancelled, but close waits for the probe to stop reading
      assertThat(pending).isCompletedExceptionally();
      assertThat(closed).isNotDone();

      // when
      continueReading.countDown();

      // then - the cancelled probe stops at the next entry and closes its reader
      assertThat(closed).succeedsWithin(Duration.ofSeconds(5));
      assertThat(readerClosed).isTrue();
    } finally {
      continueReading.countDown();
      executor.shutdownNow();
    }
  }

  @Test
  void shouldRetryProbeWhenCompactionRemovesEntryWhileReading() {
    // given - compaction removes the entry between hasNext() and next() on the first read
    final var compactedReader = mock(RaftLogReader.class);
    when(compactedReader.hasNext()).thenReturn(true);
    when(compactedReader.next()).thenThrow(new NoSuchElementException("compacted"));
    final var readers =
        new ArrayDeque<>(List.of(compactedReader, committedReaderCovering(100L, 25L)));

    final var awaiter =
        new RaftCommitAwaiter(
            () -> 25L, readers::poll, Runnable::run, ignored -> {}, ignored -> {});
    try {
      // when
      final var future = awaiter.awaitCommitIndexForPosition(100L);

      // then - the commit is proven without another commit notification
      assertThat(future).isCompletedWithValue(25L);
    } finally {
      awaiter.closeAsync();
    }
  }

  @Test
  void shouldRetryProbeWhenCompactionLeavesReaderBehind() {
    // given - compaction leaves the first reader behind at index 20, so it ends without an error
    // before the commit index 25, which holds the checkpoint committed before the awaiter listened
    final var leftBehindReader = mock(RaftLogReader.class);
    when(leftBehindReader.seekToAsqn(100L)).thenReturn(20L);
    when(leftBehindReader.hasNext()).thenReturn(false);
    final var readers =
        new ArrayDeque<>(List.of(leftBehindReader, committedReaderCovering(100L, 25L)));

    final var awaiter =
        new RaftCommitAwaiter(
            () -> 25L, readers::poll, Runnable::run, ignored -> {}, ignored -> {});
    try {
      // when
      final var future = awaiter.awaitCommitIndexForPosition(100L);

      // then - the commit is proven without another commit notification
      assertThat(future).isCompletedWithValue(25L);
    } finally {
      awaiter.closeAsync();
    }
  }

  @Test
  void shouldCompleteWaiterClaimedByCommitNotificationDespiteFailingProbe() {
    // given - every read of the committed log fails, and the probe has not run yet
    final var reader = mock(RaftLogReader.class);
    when(reader.hasNext()).thenReturn(true);
    when(reader.next()).thenThrow(new NoSuchElementException("compacted"));
    final var listenerRef = new AtomicReference<RaftApplicationEntryCommittedPositionListener>();
    final var tasks = new ArrayDeque<Runnable>();

    final var awaiter =
        new RaftCommitAwaiter(() -> 25L, () -> reader, tasks::add, listenerRef::set, ignored -> {});
    try {
      final var future = awaiter.awaitCommitIndexForPosition(100L);
      final Runnable probe = tasks.removeFirst();

      // when - Raft notifies the commit before the probe runs and fails
      listenerRef.get().onCommit(100L);
      probe.run();

      // then - the observed commit is not overridden by the failed probe
      assertThat(future).isNotDone();
      tasks.removeFirst().run();
      assertThat(future).isCompletedWithValue(25L);
    } finally {
      awaiter.closeAsync();
    }
  }

  @Test
  void shouldFailWaiterWhenProbeKeepsFailing() {
    // given - every read of the committed log fails
    final var failure = new NoSuchElementException("compacted");
    final var openedReaders = new AtomicInteger();
    final var reader = mock(RaftLogReader.class);
    when(reader.hasNext()).thenReturn(true);
    when(reader.next()).thenThrow(failure);

    final var awaiter =
        new RaftCommitAwaiter(
            () -> 25L,
            () -> {
              openedReaders.incrementAndGet();
              return reader;
            },
            Runnable::run,
            ignored -> {},
            ignored -> {});
    try {
      // when
      final var future = awaiter.awaitCommitIndexForPosition(100L);

      // then - the waiter fails instead of waiting for a notification an idle partition never sends
      assertThat(future).isCompletedExceptionally();
      assertThatThrownBy(future::join).hasCause(failure);
      assertThat(openedReaders).hasValue(RaftCommitAwaiter.MAX_PROBE_ATTEMPTS);
    } finally {
      awaiter.closeAsync();
    }
  }

  /** A reader of a committed log that ends at {@code commitIndex}, before any checkpoint. */
  private static RaftLogReader committedReaderEndingAt(final long commitIndex) {
    final var reader = mock(RaftLogReader.class);
    when(reader.seekToAsqn(anyLong())).thenReturn(commitIndex + 1);
    when(reader.hasNext()).thenReturn(false);
    return reader;
  }

  private static RaftLogReader committedReaderCovering(final long position, final long index) {
    final var reader = mock(RaftLogReader.class);
    final var entry = mock(IndexedRaftLogEntry.class);
    final var appEntry = mock(ApplicationEntry.class);
    when(reader.hasNext()).thenReturn(true, false);
    when(reader.next()).thenReturn(entry);
    when(entry.isApplicationEntry()).thenReturn(true);
    when(entry.getApplicationEntry()).thenReturn(appEntry);
    when(entry.index()).thenReturn(index);
    when(appEntry.highestPosition()).thenReturn(position);
    return reader;
  }

  @Test
  void shouldCancelPendingWaitersAndUnregisterListenerOnClose() {
    // given
    final var unregistered = new AtomicBoolean(false);
    final var emptyReader = committedReaderEndingAt(5L);

    final var awaiter =
        new RaftCommitAwaiter(
            () -> 5L,
            () -> emptyReader,
            Runnable::run,
            ignored -> {},
            ignored -> unregistered.set(true));
    final var pending = awaiter.awaitCommitIndexForPosition(50L);

    // when
    awaiter.closeAsync();

    // then
    assertThat(unregistered.get()).isTrue();
    assertThatThrownBy(pending::join).isInstanceOf(CancellationException.class);
    assertThatThrownBy(() -> awaiter.awaitCommitIndexForPosition(50L).join())
        .isInstanceOf(CancellationException.class);
  }
}
