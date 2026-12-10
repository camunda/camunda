/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

final class FixedStorageOrdinalRolloverStrategyTest {

  @Test
  void shouldIssueStorageOrdinalsInConfiguredOrder() {
    // given
    final var strategy = new FixedStorageOrdinalRolloverStrategy(List.of(11, 22, 33));

    // when
    final var issued =
        List.of(
            strategy.getNextStorageOrdinal(null),
            strategy.getNextStorageOrdinal(null),
            strategy.getNextStorageOrdinal(null));

    // then
    assertThat(issued).containsExactly(11, 22, 33);
  }

  @Test
  void shouldStartAgainAfterTheLastOrdinal() {
    // given
    final var strategy = new FixedStorageOrdinalRolloverStrategy(List.of(11, 22));
    strategy.getNextStorageOrdinal(null);
    strategy.getNextStorageOrdinal(null);

    // when
    final var next = strategy.getNextStorageOrdinal(null);

    // then
    assertThat(next).isEqualTo(11);
  }

  @Test
  void shouldRejectEmptyStorageOrdinals() {
    // given
    final List<Integer> storageOrdinals = List.of();

    // when / then
    assertThatThrownBy(() -> new FixedStorageOrdinalRolloverStrategy(storageOrdinals))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("No storage ordinals specified");
  }

  @Test
  void shouldIdentifyAsFixedGlobalStrategy() {
    // given
    final var strategy = new FixedStorageOrdinalRolloverStrategy(List.of(11));

    // when / then
    assertThat(strategy.getShortCode()).isEqualTo("fixed");
    assertThat(strategy.getScope()).isEqualTo("global");
    assertThat(strategy.getScopeId()).isEqualTo("global");
  }

  @Test
  void shouldReturnRolloverDelay() {
    // given
    final var strategy = new FixedStorageOrdinalRolloverStrategy(List.of(11));

    // when
    final var delay = strategy.getNextRolloverDelay(new StorageOrdinalRecord());

    // then
    assertThat(delay).isEqualTo(Duration.ofSeconds(10));
  }
}
