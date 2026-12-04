/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.testkit;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import io.camunda.zeebe.backup.common.ConcurrencyLimitingObjectStore;
import io.camunda.zeebe.backup.common.TracingObjectStore;
import io.camunda.zeebe.backup.metrics.MeteredObjectStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import java.util.concurrent.Semaphore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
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
        ConcurrencyLimitingObjectStore.layer(permits)
            .andThen(meteredLayer)
            .andThen(TracingObjectStore.layer(OTEL.getOpenTelemetry()))
            .wrap(new InMemoryObjectStore());
  }

  @AfterEach
  void verifyNoLeakedRequests() {
    try {
      assertThat(store).isInstanceOf(TracingObjectStore.class);
      assertThat(permits.availablePermits()).isEqualTo(MAX_CONCURRENT);
      assertThat(registry.find(INFLIGHT_METER).gauges())
          .allSatisfy(gauge -> assertThat(gauge.value()).isZero());
      assertThat(OTEL.getSpans()).isNotEmpty();
    } finally {
      metered.close();
      registry.close();
    }
  }

  @Override
  public ObjectStore store() {
    return store;
  }
}
