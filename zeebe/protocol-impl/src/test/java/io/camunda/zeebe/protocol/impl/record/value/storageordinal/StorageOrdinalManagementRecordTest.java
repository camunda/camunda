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

final class StorageOrdinalManagementRecordTest {

  @Test
  void shouldCopyAllFields() {
    // given
    final var original =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(11)
            .setCreatedAt(1_000L)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(2_000L)
            .setIssuedByStrategy("fixed")
            .setIssuedByStrategyScope("global")
            .setReplacedStorageOrdinal(10)
            .setClosedByStrategy("fixed");

    // when
    final var copy = original.copy();

    // then
    assertThat(copy).isNotSameAs(original).isEqualTo(original);
  }

  @Test
  void shouldNotChangeTheCopyWhenTheOriginalChanges() {
    // given
    final var original =
        new StorageOrdinalManagementRecord()
            .setStorageOrdinal(11)
            .setStatus(StorageOrdinalStatus.ACTIVE)
            .setIssuedByStrategyScope("global");
    final var copy = original.copy();

    // when
    original
        .setStorageOrdinal(22)
        .setStatus(StorageOrdinalStatus.CLOSED)
        .setIssuedByStrategyScope("partition:4");

    // then
    assertThat(copy.getStorageOrdinal()).isEqualTo(11);
    assertThat(copy.getStatus()).isEqualTo(StorageOrdinalStatus.ACTIVE);
    assertThat(copy.getIssuedByStrategyScope()).isEqualTo("global");
  }
}
