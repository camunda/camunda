/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.atomix.raft.RaftServer.Role;
import io.atomix.utils.concurrent.SingleThreadContext;
import io.atomix.utils.concurrent.ThreadContext;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** How a server shuts down when the shutdown fails, or when it is asked for more than once. */
final class DefaultRaftServerShutdownTest {
  @TempDir private Path directory;
  private final RaftContext context = mock(RETURNS_DEEP_STUBS);
  private final ThreadContext threadContext = new SingleThreadContext("raft-shutdown-test-%d");
  private DefaultRaftServer server;

  @BeforeEach
  void setUp() {
    when(context.getThreadContext()).thenReturn(threadContext);
    when(context.getStorage().directory()).thenReturn(directory.toFile());
    when(context.getCluster().startWithoutConfiguration())
        .thenReturn(CompletableFuture.completedFuture(null));
    // closing the context closes its thread, which drops the tasks that are still queued
    doAnswer(
            invocation -> {
              threadContext.close();
              return null;
            })
        .when(context)
        .close();
    server = new DefaultRaftServer(context);
    server.startWithoutConfiguration().join();
  }

  @AfterEach
  void tearDown() {
    threadContext.close();
  }

  @Test
  void shouldReleaseTheDirectoryWhenTheRoleCannotBeStopped() {
    // given
    doThrow(new IllegalStateException("expected")).when(context).transition(Role.INACTIVE);

    // when
    final var shutdown = server.shutdown();

    // then the server still closes what it opened, so that the partition can start again
    assertThat(shutdown).failsWithin(Duration.ofSeconds(10));
    verify(context).close();
    assertThat(DefaultRaftServer.isDirectoryInUse(directory.toFile())).isFalse();
  }

  @Test
  void shouldCompleteEveryShutdownThatIsAskedForBeforeTheFirstOneRuns() {
    // given the Raft thread is busy, so that no shutdown has run yet
    final var busy = new CountDownLatch(1);
    threadContext.execute(
        () -> {
          try {
            busy.await();
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        });

    // when
    final var first = server.shutdown();
    final var second = server.shutdown();
    busy.countDown();

    // then
    assertThat(first).succeedsWithin(Duration.ofSeconds(10));
    assertThat(second).succeedsWithin(Duration.ofSeconds(10));
    verify(context, times(1)).close();
  }

  @Test
  void shouldNotCompleteASecondShutdownWhileTheFirstOneStillCloses() throws InterruptedException {
    // given a shutdown that is closing the context
    final var closing = new CountDownLatch(1);
    final var closed = new CountDownLatch(1);
    doAnswer(
            invocation -> {
              closing.countDown();
              closed.await();
              threadContext.close();
              return null;
            })
        .when(context)
        .close();
    final var first = server.shutdown();
    assertThat(closing.await(10, TimeUnit.SECONDS)).isTrue();

    // when
    final var second = server.shutdown();

    // then the caller cannot delete or reopen the directory before it is released
    assertThat(second).isNotDone();
    assertThat(DefaultRaftServer.isDirectoryInUse(directory.toFile())).isTrue();
    closed.countDown();
    assertThat(first).succeedsWithin(Duration.ofSeconds(10));
    assertThat(second).succeedsWithin(Duration.ofSeconds(10));
    assertThat(DefaultRaftServer.isDirectoryInUse(directory.toFile())).isFalse();
  }
}
