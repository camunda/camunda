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
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(5);

    // when
    final var copy = original.copy();

    // then
    assertThat(copy).isNotSameAs(original).isEqualTo(original);
    assertThat(copy.getReplacedStorageOrdinal()).isEqualTo(5);
  }

  @Test
  void shouldNotChangeTheCopyWhenTheOriginalChanges() {
    // given
    final var original =
        new StorageOrdinalPartitionRecord()
            .setStorageOrdinal(11)
            .setPartitionId(3)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setTransitionedAt(1_000L)
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(5);
    final var copy = original.copy();

    // when
    original
        .setStorageOrdinal(22)
        .setPartitionId(4)
        .setStatus(StorageOrdinalStatus.CLOSED)
        .setTransitionedAt(2_000L)
        .setIssuedByStrategyScope("partition:4")
        .setReplacedStorageOrdinal(9);

    // then
    assertThat(copy.getStorageOrdinal()).isEqualTo(11);
    assertThat(copy.getPartitionId()).isEqualTo(3);
    assertThat(copy.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(copy.getTransitionedAt()).isEqualTo(1_000L);
    assertThat(copy.getIssuedByStrategyScope()).isEqualTo("global");
    assertThat(copy.getReplacedStorageOrdinal()).isEqualTo(5);
  }

  @Test
  void shouldHaveNoReplacedStorageOrdinalByDefault() {
    // when
    final var record = new StorageOrdinalPartitionRecord();

    // then
    assertThat(record.getReplacedStorageOrdinal()).isEqualTo(-1);
  }
}
