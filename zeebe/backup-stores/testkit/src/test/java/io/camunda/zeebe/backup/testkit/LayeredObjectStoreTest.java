/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.common.TracingObjectStore;
import io.camunda.zeebe.backup.metrics.MeteredObjectStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * Runs the {@link ObjectStoreContractTest} against an {@link InMemoryObjectStore} wrapped by all
 * built-in layers, and verifies after each test that no permit or in-flight request leaked.
 */
final class LayeredObjectStoreTest implements ObjectStoreContractTest {

  @RegisterExtension static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

  private static final int MAX_CONCURRENT = 4;
  private static final String INFLIGHT_METER = "zeebe.backup.object.store.inflight";

  private final Semaphore permits = new Semaphore(MAX_CONCURRENT);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private MeteredObjectStore metered;
  private ObjectStore store;

  @BeforeEach
  void setUp() {
    final ObjectStoreLayer meteredLayer =
        delegate -> metered = new MeteredObjectStore(delegate, registry);
    store =
        meteredLayer
            .andThen(TracingObjectStore.layer(OTEL.getOpenTelemetry()))
            .andThen(ConcurrencyLimitingObjectStore.layer(permits))
            .wrap(new InMemoryObjectStore());
  }

  @AfterEach
  void verifyNoLeakedRequests() {
    try {
      assertThat(store).isInstanceOf(ConcurrencyLimitingObjectStore.class);
      assertThat(permits.availablePermits()).isEqualTo(MAX_CONCURRENT);
      assertThat(registry.find(INFLIGHT_METER).gauges())
          .allSatisfy(gauge -> assertThat(gauge.value()).isZero());
      assertThat(OTEL.getSpans()).isNotEmpty();
    } finally {
      metered.close();
      registry.close();
    }
  }

  @Test
  void shouldMeasureRawStoreAfterConcurrencyGuard() throws Exception {
    // given: a 1-permit limiter outside MeteredObjectStore so queued callers do not enter metrics
    final var singlePermit = new Semaphore(1);
    final var localRegistry = new SimpleMeterRegistry();
    final var entered = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var localMetered = new MeteredObjectStore[1];
    final var guarded =
        ((ObjectStoreLayer)
                delegate -> localMetered[0] = new MeteredObjectStore(delegate, localRegistry))
            .andThen(TracingObjectStore.layer(OTEL.getOpenTelemetry()))
            .andThen(ConcurrencyLimitingObjectStore.layer(singlePermit))
            .wrap(
                new ForwardingObjectStore(new InMemoryObjectStore()) {
                  @Override
                  public void put(final String key, final byte[] content) {
                    entered.countDown();
                    try {
                      assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (final InterruptedException e) {
                      Thread.currentThread().interrupt();
                      throw new IllegalStateException(e);
                    }
                    super.put(key, content);
                  }
                });

    try (final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final var first = executor.submit(() -> guarded.put("a", new byte[] {1}));
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      final var second = executor.submit(() -> guarded.put("b", new byte[] {2}));
      while (!singlePermit.hasQueuedThreads()) {
        Thread.onSpinWait();
      }

      // then: only the 1 active backend call is counted in-flight; the queued waiter is excluded
      final var putInflight = localRegistry.find(INFLIGHT_METER).tag("operation", "put").gauge();
      assertThat(putInflight).isNotNull();
      assertThat(putInflight.value()).isEqualTo(1.0);

      release.countDown();
      first.get(5, TimeUnit.SECONDS);
      second.get(5, TimeUnit.SECONDS);
      assertThat(putInflight.value()).isZero();
    } finally {
      if (localMetered[0] != null) {
        localMetered[0].close();
      }
      localRegistry.close();
    }
  }

  @Override
  public ObjectStore store() {
    return store;
  }
}
