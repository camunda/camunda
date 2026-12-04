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
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class InMemoryObjectStoreTest implements ObjectStoreContractTest {

  private InMemoryObjectStore store;

  @BeforeEach
  void setUp() {
    store = new InMemoryObjectStore();
  }

  @Override
  public ObjectStore store() {
    return store;
  }

  @Test
  void shouldUseInjectedClockAndIsolateMutatedBuffers() {
    final var now = new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));
    final var clock =
        new Clock() {
          @Override
          public ZoneOffset getZone() {
            return ZoneOffset.UTC;
          }

          @Override
          public Clock withZone(final java.time.ZoneId zone) {
            return this;
          }

          @Override
          public Instant instant() {
            return now.get();
          }
        };
    final var timed = new InMemoryObjectStore(clock);

    final var input = new byte[] {1, 2, 3};
    timed.put("a/1", input);
    input[0] = 99;

    final var fetched = timed.get("a/1").orElseThrow();
    assertThat(fetched).containsExactly(1, 2, 3);
    fetched[1] = 88;
    assertThat(timed.get("a/1")).hasValue(new byte[] {1, 2, 3});
    assertThat(timed.head("a/1").orElseThrow().lastModified())
        .isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));

    now.set(Instant.parse("2026-01-02T00:00:00Z"));
    timed.put("a/1", new byte[] {4});
    assertThat(timed.head("a/1").orElseThrow().lastModified())
        .isEqualTo(Instant.parse("2026-01-02T00:00:00Z"));
  }
}
