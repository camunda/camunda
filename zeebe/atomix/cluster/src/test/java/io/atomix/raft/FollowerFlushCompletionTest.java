/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.impl.RaftContext;
import io.atomix.raft.protocol.AppendResponse;
import io.atomix.raft.protocol.InternalAppendRequest;
import io.atomix.raft.storage.log.entry.InitialEntry;
import io.atomix.raft.storage.log.entry.RaftLogEntry;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class FollowerFlushCompletionTest {
  private static final MemberId FOLLOWER = MemberId.from("1");
  private final ControllableRaftContexts raft = new ControllableRaftContexts(2);
  private final CompletableFuture<Void> flush = new CompletableFuture<>();
  private RaftContext follower;
  private boolean flushRequested;

  @BeforeEach
  void setUp(@TempDir final Path directory) throws Exception {
    raft.setFlusherFactory(
        FOLLOWER,
        ignored ->
            (journal, index) -> {
              flushRequested = true;
              return flush;
            });
    raft.setup(directory, new Random(1));
    follower = raft.getRaftContext(FOLLOWER);
    follower.getLog().append(new RaftLogEntry(1, new InitialEntry()));
  }

  private CompletableFuture<AppendResponse> queueFlushCallback() throws Exception {
    // A heartbeat covers a previously appended but not yet durable entry.
    final var entry = follower.getLog().getLastEntry();
    final var heartbeat =
        new InternalAppendRequest(
            entry.term(),
            MemberId.from("0"),
            entry.index(),
            entry.term(),
            entry.index(),
            List.of());
    final var response = follower.getRaftRole().onAppend(heartbeat);
    follower.getLog().forceFlush();
    flush.complete(null);
    assertThat(response).isNotDone();
    return response;
  }

  @AfterEach
  void shutdown() throws IOException {
    raft.shutdown();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldFailSnapshotFlushOnCloseWhetherQueuedOrAlreadyStarted(final boolean started) {
    // given
    final var snapshot = follower.flushLog();
    if (started) {
      raft.runUntilDone(FOLLOWER);
    }
    assertThat(flushRequested).isEqualTo(started);
    assertThat(snapshot).isNotDone();

    // when - shutdown can discard any queued work
    raft.getRaftServers().remove(FOLLOWER).close();

    // then - neither this request nor a late one needs the Raft executor to finish
    assertThat(snapshot).isCompletedExceptionally();
    assertThat(follower.flushLog()).isCompletedExceptionally();
    raft.runUntilDone(FOLLOWER);
    assertThat(flushRequested).isEqualTo(started);
  }

  @Test
  void shouldWaitForDurabilityBeforeCompletingASnapshotFlush() throws Exception {
    // given
    final var snapshot = follower.flushLog();
    raft.runUntilDone(FOLLOWER);
    assertThat(snapshot).isNotDone();

    // when
    follower.getLog().forceFlush();
    flush.complete(null);

    // then
    assertThat(snapshot).isCompleted();
  }

  @Test
  void shouldFailTheSnapshotWhenTheForceFails() {
    // given
    final var snapshot = follower.flushLog();
    raft.runUntilDone(FOLLOWER);
    final var failure = new IOException("force failed");

    // when
    flush.completeExceptionally(failure);

    // then
    assertThat(snapshot.exceptionNow()).isSameAs(failure);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldCancelTheQueuedResponseOnDeactivationOrClose(final boolean close) throws Exception {
    // given - the force succeeded but its callback has not run yet
    final var response = queueFlushCallback();
    final long before = follower.getCommitIndex();

    // when - exercise close independently of the normal transition to inactive
    if (close) {
      raft.getRaftServers().remove(FOLLOWER).close();
    } else {
      follower.transition(Role.INACTIVE);
    }

    // then - the deterministic executor retains queued tasks even after close
    assertThat(response).isCancelled();
    raft.runUntilDone(FOLLOWER);
    assertThat(follower.getCommitIndex()).isEqualTo(before);
  }

  @Test
  void shouldFailTheResponseAndPropagateACommitFailureToTheRaftThread() throws Exception {
    // given
    final var response = queueFlushCallback();
    final var failure = new IllegalStateException("injected commit failure");
    follower.addCommitListener(
        index -> {
          throw failure;
        });

    // when - the deterministic executor reports uncaught exceptions as assertion failures
    assertThatThrownBy(() -> raft.runUntilDone(FOLLOWER))
        .isInstanceOf(AssertionError.class)
        .hasMessageContaining(failure.getMessage());

    // then
    assertThat(response.exceptionNow()).isSameAs(failure);
  }
}
