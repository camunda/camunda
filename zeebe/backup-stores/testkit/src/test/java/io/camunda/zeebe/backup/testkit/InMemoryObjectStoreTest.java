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
  void shouldUseInjectedClockForLastModified() {
    // given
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

    // when
    timed.put("a/1", new byte[] {1});
    final var firstModified = timed.head("a/1").orElseThrow().lastModified();
    now.set(Instant.parse("2026-01-02T00:00:00Z"));
    timed.put("a/1", new byte[] {4});
    final var secondModified = timed.head("a/1").orElseThrow().lastModified();

    // then
    assertThat(firstModified).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
    assertThat(secondModified).isEqualTo(Instant.parse("2026-01-02T00:00:00Z"));
  }

  @Test
  void shouldDefensivelyCopyPutAndGetBuffers() {
    // given
    final var input = new byte[] {1, 2, 3};

    // when
    store.put("a/1", input);
    input[0] = 99;
    final var fetched = store.get("a/1").orElseThrow();
    fetched[1] = 88;

    // then
    assertThat(store.get("a/1")).hasValue(new byte[] {1, 2, 3});
  }
}
