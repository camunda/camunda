/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.storageordinal;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

final class PersistedPartitionStorageOrdinalTest {

  @Test
  void shouldWrapAllFieldsOfTheRecord() {
    // given
    final var record =
        new StorageOrdinalPartitionRecord()
            .setStorageOrdinal(7)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(2_000L)
            .setIssuedByStrategyScope("global");

    // when
    final var persisted = new PersistedPartitionStorageOrdinal().wrap(record);

    // then
    assertThat(persisted.getStorageOrdinal()).isEqualTo(7);
    assertThat(persisted.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(persisted.getTransitionedAt()).isEqualTo(2_000L);
    assertThat(persisted.getIssuedByStrategyScope()).isEqualTo("global");
  }

  @Test
  void shouldCopyAllFields() {
    // given
    final var original =
        new PersistedPartitionStorageOrdinal()
            .setStorageOrdinal(7)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(2_000L)
            .setIssuedByStrategyScope("global");

    // when
    final var copy = original.copy();
    original
        .setStorageOrdinal(8)
        .setStatus(StorageOrdinalStatus.ACTIVE)
        .setTransitionedAt(4_000L)
        .setIssuedByStrategyScope("4");

    // then
    assertThat(copy).isNotSameAs(original);
    assertThat(copy.getStorageOrdinal()).isEqualTo(7);
    assertThat(copy.getStatus()).isEqualTo(StorageOrdinalStatus.CLOSED);
    assertThat(copy.getTransitionedAt()).isEqualTo(2_000L);
    assertThat(copy.getIssuedByStrategyScope()).isEqualTo("global");
  }

  @Test
  void shouldSerializeWithDefaultFields() {
    // given
    final var persisted = new PersistedPartitionStorageOrdinal().setStorageOrdinal(1);
    final var buffer = new UnsafeBuffer(new byte[persisted.getLength()]);
    persisted.write(buffer, 0);

    // when
    final var readBack = new PersistedPartitionStorageOrdinal();
    readBack.wrap(buffer, 0, persisted.getLength());

    // then
    assertThat(readBack.getStorageOrdinal()).isEqualTo(1);
    assertThat(readBack.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(readBack.getTransitionedAt()).isEqualTo(-1L);
    assertThat(readBack.getIssuedByStrategyScope()).isEmpty();
  }
}
