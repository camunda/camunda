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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.raft.RaftApplicationEntryCommittedPositionListener;
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.storage.log.RaftLogReader;
import io.atomix.raft.storage.log.entry.ApplicationEntry;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class RaftCommitAwaiterTest {

  @Test
  void shouldWaitUntilCommittedPositionReachesCheckpointPosition() {
    // given
    final var commitIndex = new AtomicLong(10L);
    final var listenerRef = new AtomicReference<RaftApplicationEntryCommittedPositionListener>();
    final var emptyReader = mock(RaftLogReader.class);
    when(emptyReader.hasNext()).thenReturn(false);

    try (final var awaiter =
        new RaftCommitAwaiter(
            commitIndex::get, () -> emptyReader, listenerRef::set, ignored -> {})) {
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

    try (final var awaiter =
        new RaftCommitAwaiter(commitIndex::get, () -> reader, ignored -> {}, ignored -> {})) {
      // when
      final var future = awaiter.awaitCommitIndexForPosition(100L);

      // then
      assertThat(future.isDone()).isTrue();
      assertThat(future.join()).isEqualTo(25L);
    }
  }

  @Test
  void shouldCancelPendingWaitersAndUnregisterListenerOnClose() {
    // given
    final var unregistered = new AtomicBoolean(false);
    final var emptyReader = mock(RaftLogReader.class);
    when(emptyReader.hasNext()).thenReturn(false);

    final var awaiter =
        new RaftCommitAwaiter(
            () -> 5L, () -> emptyReader, ignored -> {}, ignored -> unregistered.set(true));
    final var pending = awaiter.awaitCommitIndexForPosition(50L);

    // when
    awaiter.close();

    // then
    assertThat(unregistered.get()).isTrue();
    assertThatThrownBy(pending::join).isInstanceOf(CancellationException.class);
    assertThatThrownBy(() -> awaiter.awaitCommitIndexForPosition(50L).join())
        .isInstanceOf(CancellationException.class);
  }
}
