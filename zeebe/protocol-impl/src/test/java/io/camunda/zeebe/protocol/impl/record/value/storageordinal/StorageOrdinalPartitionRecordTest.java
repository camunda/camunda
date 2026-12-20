/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.storageordinal;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import org.junit.jupiter.api.Test;

final class StorageOrdinalPartitionRecordTest {

  @Test
  void shouldCopyAllFields() {
    // given
    final var original =
        new StorageOrdinalPartitionRecord()
            .setStorageOrdinal(11)
            .setPartitionId(3)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(2_000L)
            .setIssuedByStrategyScope("global");

    // when
    final var copy = original.copy();

    // then
    assertThat(copy).isNotSameAs(original).isEqualTo(original);
  }

  @Test
  void shouldNotChangeTheCopyWhenTheOriginalChanges() {
    // given
    final var original =
        new StorageOrdinalPartitionRecord()
            .setStorageOrdinal(11)
            .setPartitionId(3)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategyScope("global");
    final var copy = original.copy();

    // when
    original
        .setStorageOrdinal(22)
        .setPartitionId(4)
        .setStatus(StorageOrdinalStatus.CLOSED)
        .setIssuedByStrategyScope("partition:4");

    // then
    assertThat(copy.getStorageOrdinal()).isEqualTo(11);
    assertThat(copy.getPartitionId()).isEqualTo(3);
    assertThat(copy.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(copy.getIssuedByStrategyScope()).isEqualTo("global");
  }
}
