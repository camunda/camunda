/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class DeterministicHistorySupplierTest {

  @Test
  void shouldDeferWhenClusterIdIsAbsent() {
    // given
    final var supplier = new DeterministicHistorySupplier(Optional::empty, "default");

    // when
    final var current = supplier.current();

    // then
    assertThat(current).isEmpty();
  }

  @Test
  void shouldDeferWhenClusterIdIsBlank() {
    // given
    final var supplier = new DeterministicHistorySupplier(() -> Optional.of("   "), "default");

    // when
    final var current = supplier.current();

    // then
    assertThat(current).isEmpty();
  }

  @Test
  void shouldResolveDeterministicUuidV5HistoryOnceClusterIdAppears() {
    // given
    final var clusterId = new AtomicReference<Optional<String>>(Optional.empty());
    final var supplier = new DeterministicHistorySupplier(clusterId::get, "default");
    assertThat(supplier.current()).isEmpty();
    clusterId.set(Optional.of("cluster-123"));

    // when
    final var first = supplier.current();
    final var second = supplier.current();

    // then
    assertThat(first).isPresent();
    assertThat(first.get().clusterId()).isEqualTo("cluster-123");
    assertThat(first.get().tenantId()).isEqualTo("default");
    assertThat(first.get().createdAt()).isEqualTo(Instant.parse("2000-01-01T00:00:00Z"));
    assertThat(first.get().historyId().version()).isEqualTo(5);
    assertThat(first.get().historyId().variant()).isEqualTo(2);
    assertThat(second).isEqualTo(first);
  }

  @Test
  void shouldAvoidLengthPrefixCollisionsBetweenClusterAndTenantIds() {
    // given / when
    final UUID id1 = DeterministicHistorySupplier.historyId("a/b", "c");
    final UUID id2 = DeterministicHistorySupplier.historyId("a", "b/c");
    final UUID id1Again = DeterministicHistorySupplier.historyId("a/b", "c");

    // then
    assertThat(id1).isEqualTo(id1Again).isNotEqualTo(id2);
  }

  @Test
  void shouldProduceDistinctHistoriesPerClusterAndTenant() {
    // given / when
    final UUID t1 = DeterministicHistorySupplier.historyId("cluster-1", "tenant-a");
    final UUID t2 = DeterministicHistorySupplier.historyId("cluster-1", "tenant-b");
    final UUID c2 = DeterministicHistorySupplier.historyId("cluster-2", "tenant-a");

    // then
    assertThat(t1).isNotEqualTo(t2).isNotEqualTo(c2);
    assertThat(t2).isNotEqualTo(c2);
  }

  @Test
  void shouldProduceRfc4122UuidV5Vector() {
    // given
    final UUID expected =
        expectedUuidV5(
            UUID.fromString("6f0c1c1e-5d8b-4c57-9a47-2f6d3a8d4b11"), "9:cluster-1/default");

    // when
    final UUID actual = DeterministicHistorySupplier.historyId("cluster-1", "default");

    // then
    assertThat(actual).isEqualTo(expected);
  }

  @Test
  void shouldRejectBlankTenantIdInSupplierConstructor() {
    // given / when / then
    assertThatThrownBy(() -> new DeterministicHistorySupplier(() -> Optional.of("c"), " "))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectBlankClusterIdInFixedConstructor() {
    // given / when / then
    assertThatThrownBy(() -> new DeterministicHistorySupplier(" ", "default"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectEmptyClusterIdInHistoryId() {
    // given / when / then
    assertThatThrownBy(() -> DeterministicHistorySupplier.historyId("", "default"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static UUID expectedUuidV5(final UUID namespace, final String name) {
    try {
      final var sha1 = MessageDigest.getInstance("SHA-1");
      final var bb = ByteBuffer.allocate(16);
      bb.putLong(namespace.getMostSignificantBits());
      bb.putLong(namespace.getLeastSignificantBits());
      sha1.update(bb.array());
      sha1.update(name.getBytes(StandardCharsets.UTF_8));
      final byte[] h = sha1.digest();
      h[6] = (byte) ((h[6] & 0x0f) | 0x50);
      h[8] = (byte) ((h[8] & 0x3f) | 0x80);
      final var out = ByteBuffer.wrap(h);
      return new UUID(out.getLong(), out.getLong());
    } catch (final Exception e) {
      throw new AssertionError(e);
    }
  }
}
