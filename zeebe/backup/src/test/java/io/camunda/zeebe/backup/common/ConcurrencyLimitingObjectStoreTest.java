/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class ConcurrencyLimitingObjectStoreTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(30);

  private final InMemoryObjectStore backing = new InMemoryObjectStore();
  private final String key = "objects/" + UUID.randomUUID();

  @Test
  void shouldHoldPermitWhileRequestRuns() {
    // given
    final var permits = new Semaphore(1);
    final var observedPermits = new AtomicInteger(-1);
    final var store =
        new ConcurrencyLimitingObjectStore(
            new ForwardingObjectStore(backing) {
              @Override
              public Optional<byte[]> get(final String key) {
                observedPermits.set(permits.availablePermits());
                return super.get(key);
              }
            },
            permits);
    backing.put(key, new byte[] {1});

    // when
    final var result = store.get(key);

    // then
    assertThat(result).hasValue(new byte[] {1});
    assertThat(observedPermits).hasValue(0);
    assertThat(permits.availablePermits()).isOne();
  }

  @Test
  void shouldNotDeleteBatchWithoutPermit() {
    // given
    final var store = new ConcurrencyLimitingObjectStore(backing, new Semaphore(0));
    backing.put(key, new byte[0]);
    Thread.currentThread().interrupt();

    // when
    final var thrown = catchThrowable(() -> store.delete(List.of(key)));

    // then
    assertThat(Thread.interrupted()).isTrue();
    assertThat(thrown).isInstanceOf(UncheckedIOException.class);
    assertThat(backing.head(key)).isPresent();
  }

  @Test
  void shouldReleasePermitWhenRequestFails() {
    // given
    final var permits = new Semaphore(1);
    final var store = new ConcurrencyLimitingObjectStore(backing, permits);

    // when
    assertThatThrownBy(() -> store.put("/invalid", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);

    // then
    assertThat(permits.availablePermits()).isOne();
  }

  @Test
  void shouldNotExceedMaxConcurrentRequests() throws Exception {
    // given
    final int maxConcurrent = 2;
    final var running = new AtomicInteger();
    final var maxRunning = new AtomicInteger();
    final var allAdmittedEntered = new CountDownLatch(maxConcurrent);
    final var proceed = new CountDownLatch(1);
    final var store =
        ConcurrencyLimitingObjectStore.layer(maxConcurrent)
            .wrap(
                new ForwardingObjectStore(backing) {
                  @Override
                  public void delete(final String key) {
                    maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
                    allAdmittedEntered.countDown();
                    try {
                      proceed.await();
                    } catch (final InterruptedException e) {
                      Thread.currentThread().interrupt();
                    }
                    running.decrementAndGet();
                    super.delete(key);
                  }
                });

    // when
    final var futures = new ArrayList<Future<?>>();
    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < 8; i++) {
        futures.add(executor.submit(() -> store.delete(key)));
      }
      final int runningWhileBlocked;
      try {
        assertThat(allAdmittedEntered.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
        runningWhileBlocked = running.get();
      } finally {
        // release admitted tasks even on failure, otherwise the executor's close() never returns
        proceed.countDown();
      }
      for (final var future : futures) {
        future.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
      }

      // then
      assertThat(runningWhileBlocked).isEqualTo(maxConcurrent);
    }
    assertThat(maxRunning).hasValue(maxConcurrent);
  }

  @Test
  void shouldHoldPermitUntilStreamIsClosed() throws Exception {
    // given
    final var permits = new Semaphore(1);
    final var store = new ConcurrencyLimitingObjectStore(backing, permits);
    backing.put(key, new byte[] {1, 2, 3});

    // when
    final var stream = store.openStream(key).orElseThrow();
    final int permitsWhileOpen = permits.availablePermits();
    final var content = stream.readAllBytes();
    stream.close();
    stream.close();

    // then
    assertThat(content).containsExactly(1, 2, 3);
    assertThat(permitsWhileOpen).isZero();
    assertThat(permits.availablePermits()).isOne();
  }

  @Test
  void shouldHoldPermitUntilRangeStreamIsClosed() throws Exception {
    // given
    final var permits = new Semaphore(1);
    final var store = new ConcurrencyLimitingObjectStore(backing, permits);
    backing.put(key, new byte[] {1, 2, 3});

    // when
    final var stream = store.openRange(key, 1, 5).orElseThrow();
    final int permitsWhileOpen = permits.availablePermits();
    final var content = stream.readAllBytes();
    stream.close();
    stream.close();

    // then
    assertThat(content).containsExactly(2, 3);
    assertThat(permitsWhileOpen).isZero();
    assertThat(permits.availablePermits()).isOne();
  }

  @Test
  void shouldReleasePermitWhenStreamedObjectIsMissing() {
    // given
    final var permits = new Semaphore(1);
    final var store = new ConcurrencyLimitingObjectStore(backing, permits);

    // when
    final var stream = store.openStream(key);
    final var range = store.openRange(key, 0, 10);

    // then
    assertThat(stream).isEmpty();
    assertThat(range).isEmpty();
    assertThat(permits.availablePermits()).isOne();
  }

  @Test
  void shouldReleasePermitWhenOpeningStreamFails() {
    // given
    final var permits = new Semaphore(1);
    final var store =
        new ConcurrencyLimitingObjectStore(
            new ForwardingObjectStore(backing) {
              @Override
              public Optional<InputStream> openStream(final String key) {
                throw new IllegalStateException("expected");
              }
            },
            permits);

    // when
    assertThatThrownBy(() -> store.openStream(key)).isInstanceOf(IllegalStateException.class);

    // then
    assertThat(permits.availablePermits()).isOne();
  }

  @Test
  void shouldRestoreInterruptFlagWhenInterruptedWhileWaitingForPermit() {
    // given
    final var permits = new Semaphore(0);
    final var delegateCalls = new AtomicInteger();
    final var store =
        new ConcurrencyLimitingObjectStore(
            new ForwardingObjectStore(backing) {
              @Override
              public Optional<byte[]> get(final String key) {
                delegateCalls.incrementAndGet();
                return super.get(key);
              }
            },
            permits);
    Thread.currentThread().interrupt();

    // when
    final var thrown = catchThrowable(() -> store.get(key));

    // then
    final boolean interrupted = Thread.interrupted();
    assertThat(thrown)
        .isInstanceOf(UncheckedIOException.class)
        .hasCauseInstanceOf(InterruptedIOException.class);
    assertThat(interrupted).isTrue();
    assertThat(delegateCalls).hasValue(0);
    assertThat(permits.availablePermits()).isZero();
  }

  @Test
  void shouldShareSemaphoreAcrossStoresWrappedBySameLayer() throws Exception {
    // given
    final var layer = ConcurrencyLimitingObjectStore.layer(1);
    final var first = layer.wrap(backing);
    final var second = layer.wrap(new InMemoryObjectStore());
    backing.put(key, new byte[] {1});
    final var stream = first.openStream(key).orElseThrow();

    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      // when
      final var blocked = executor.submit(() -> second.head(key));
      try {
        // then
        assertThatThrownBy(() -> blocked.get(200, TimeUnit.MILLISECONDS))
            .isInstanceOf(TimeoutException.class);
        stream.close();
        assertThat(blocked.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isEmpty();
      } finally {
        blocked.cancel(true);
        stream.close();
      }
    }
  }

  @Test
  void shouldRejectNonPositiveMaxConcurrent() {
    assertThatThrownBy(() -> ConcurrencyLimitingObjectStore.layer(0))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldForwardAwaitReplicationWithoutPermit() {
    // given
    final ObjectStore store = new ConcurrencyLimitingObjectStore(backing, new Semaphore(0));

    // when - then
    store.awaitReplication(List.of(key));
  }
}
