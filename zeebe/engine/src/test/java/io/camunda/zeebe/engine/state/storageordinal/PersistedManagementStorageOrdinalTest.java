/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.storageordinal;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class PersistedManagementStorageOrdinalTest {

  @Test
  void shouldWrapAllFieldsOfTheRecord() {
    // given
    final var record =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(7)
            .setCreatedAt(1_000L)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(2_000L)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(6)
            .setClosedByStrategy("manual");

    // when
    final var persisted = new PersistedManagementStorageOrdinal().wrap(record);

    // then
    assertThat(persisted.getStorageOrdinal()).isEqualTo(7);
    assertThat(persisted.getCreatedAt()).isEqualTo(1_000L);
    assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(persisted.getTransitionedAt()).isEqualTo(2_000L);
    assertThat(persisted.getIssuedByStrategy()).isEqualTo("fixed");
    assertThat(persisted.getIssuedByStrategyScope()).isEqualTo("global");
    assertThat(persisted.getReplacedStorageOrdinal()).isEqualTo(6);
    assertThat(persisted.getClosedByStrategy()).isEqualTo("manual");
  }

  @Test
  void shouldCopyAllFields() {
    // given
    final var original =
        new PersistedManagementStorageOrdinal()
            .setStorageOrdinal(7)
            .setCreatedAt(1_000L)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(2_000L)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(6)
            .setClosedByStrategy("manual");

    // when
    final var copy = original.copy();
    original
        .setStorageOrdinal(8)
        .setCreatedAt(3_000L)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(4_000L)
        .setIssuedByStrategy("other")
        .setIssuedByStrategyScope("4")
        .setReplacedStorageOrdinal(7)
        .setClosedByStrategy("");

    // then
    assertThat(copy).isNotSameAs(original);
    assertThat(copy.getStorageOrdinal()).isEqualTo(7);
    assertThat(copy.getCreatedAt()).isEqualTo(1_000L);
    assertThat(copy.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(copy.getTransitionedAt()).isEqualTo(2_000L);
    assertThat(copy.getIssuedByStrategy()).isEqualTo("fixed");
    assertThat(copy.getIssuedByStrategyScope()).isEqualTo("global");
    assertThat(copy.getReplacedStorageOrdinal()).isEqualTo(6);
    assertThat(copy.getClosedByStrategy()).isEqualTo("manual");
  }

  @Test
  void shouldSerializeWithDefaultStrategyFields() {
    // given
    final var persisted = new PersistedManagementStorageOrdinal().setStorageOrdinal(1);
    final var buffer = new UnsafeBuffer(new byte[persisted.getLength()]);
    persisted.write(buffer, 0);

    // when
    final var readBack = new PersistedManagementStorageOrdinal();
    readBack.wrap(buffer, 0, persisted.getLength());

    // then
    assertThat(readBack.getStorageOrdinal()).isEqualTo(1);
    assertThat(readBack.getIssuedByStrategy()).isEmpty();
    assertThat(readBack.getIssuedByStrategyScope()).isEmpty();
    assertThat(readBack.getReplacedStorageOrdinal()).isEqualTo(-1);
    assertThat(readBack.getClosedByStrategy()).isEmpty();
  }
}
