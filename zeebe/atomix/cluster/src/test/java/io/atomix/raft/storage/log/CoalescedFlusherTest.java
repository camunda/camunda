/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.storage.log;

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
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.Journal;
import java.io.IOError;
import java.io.IOException;
import java.util.ArrayList;
import java.util.stream.Stream;
import org.jmock.lib.concurrent.DeterministicScheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

final class CoalescedFlusherTest {
  private final DeterministicScheduler scheduler = new DeterministicScheduler();
  private final CoalescedFlusher flusher =
      new CoalescedFlusher(new DeterministicSingleThreadContext(scheduler, MemberId.from("test")));
  private final Journal journal = mock(Journal.class);

  @BeforeEach
  void openJournal() {
    when(journal.isOpen()).thenReturn(true);
  }

  @AfterEach
  void closeFlusher() {
    flusher.close();
  }

  @Test
  void shouldSkipFlushForDurableIndex() throws FlushException {
    // given
    when(journal.getLastFlushedIndex()).thenReturn(5L);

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
  void shouldCompleteDurableRequestWithoutWaitingForFailingFlush() throws FlushException {
    // given
    when(journal.getLastFlushedIndex()).thenReturn(5L);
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
              when(journal.getLastFlushedIndex()).thenReturn(index);
              return null;
            })
        .when(journal)
        .flush();
    scheduler.runNextPendingCommand();
  }
}
