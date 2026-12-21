/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import io.camunda.secretstore.SecretStoreUnavailableException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

final class CallTimeoutTest {

  private final ExecutorService executor = Executors.newCachedThreadPool();

  @AfterEach
  void tearDown() {
    executor.shutdownNow();
  }

  @Test
  void shouldRefuseACallerThatIsAlreadyInterruptedWithoutRunningTheCall() {
    // given
    final var timeout = new CallTimeout(executor, Duration.ofSeconds(30));
    final var ran = new AtomicBoolean();

    // when
    Thread.currentThread().interrupt();
    final @Nullable Throwable thrown;
    final boolean stillInterrupted;
    try {
      thrown = thrownBy(() -> timeout.call("read", () -> ran.getAndSet(true)));
      stillInterrupted = Thread.currentThread().isInterrupted();
    } finally {
      Thread.interrupted();
    }

    // then
    assertThat(thrown)
        .isInstanceOf(SecretStoreUnavailableException.class)
        .hasMessageContaining("Interrupted");
    assertThat(stillInterrupted).isTrue();
    assertThat(ran).isFalse();
  }

  @Test
  void shouldStopWaitingWhenInterruptedAndKeepTheInterruptAndInterruptTheCall() throws Exception {
    // given: a call that never ends by itself
    final var timeout = new CallTimeout(executor, Duration.ofSeconds(30));
    final var started = new CountDownLatch(1);
    final var callInterrupted = new CountDownLatch(1);
    final var flagKept = new AtomicBoolean();
    final var outcome = new CompletableFuture<@Nullable Throwable>();
    final var caller =
        new Thread(
            () -> {
              final var thrown =
                  thrownBy(
                      () ->
                          timeout.call(
                              "read",
                              () -> {
                                started.countDown();
                                try {
                                  new CountDownLatch(1).await();
                                } catch (final InterruptedException e) {
                                  callInterrupted.countDown();
                                }
                                return "never read";
                              }));
              flagKept.set(Thread.currentThread().isInterrupted());
              outcome.complete(thrown);
            });
    caller.start();
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

    // when
    caller.interrupt();

    // then
    assertThat(outcome.get(10, TimeUnit.SECONDS))
        .isInstanceOf(SecretStoreUnavailableException.class)
        .hasMessageContaining("Interrupted");
    assertThat(flagKept).isTrue();
    assertThat(callInterrupted.await(10, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void shouldAcceptATimeoutTooLongForNanoseconds() {
    // given: Duration.toNanos would throw for this
    final var timeout = new CallTimeout(executor, Duration.ofSeconds(Long.MAX_VALUE));

    // when / then
    assertThatCode(() -> assertThat(timeout.call("read", () -> "ok")).isEqualTo("ok"))
        .doesNotThrowAnyException();
  }

  private static @Nullable Throwable thrownBy(final CallTimeout.VaultCall<?> call) {
    try {
      call.run();
      return null;
    } catch (final Throwable e) {
      return e;
    }
  }
}
