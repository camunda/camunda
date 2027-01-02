/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import java.time.Instant;
import java.time.InstantSource;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

final class StorageOrdinalRolloverStrategyFactoryTest {

  private final AtomicLong now = new AtomicLong();
  private final InstantSource clock = () -> Instant.ofEpochMilli(now.get());

  @Test
  void shouldCreateFixedStrategyWithTheConfiguredStorageOrdinals() {
    // given
    final var config =
        new EngineConfiguration()
            .setArchiverlessEnabled(true)
            .setFixedStorageOrdinals(List.of(11, 22));

    // when
    final var strategies =
        StorageOrdinalRolloverStrategyFactory.getEnabledStrategies(config, clock);

    // then
    assertThat(strategies)
        .singleElement()
        .isInstanceOfSatisfying(
            FixedStorageOrdinalRolloverStrategy.class,
            strategy -> {
              assertThat(strategy.getNextStorageOrdinal(null)).isEqualTo(11);
              assertThat(strategy.getNextStorageOrdinal(active(11))).isEqualTo(22);
              assertThat(strategy.getNextStorageOrdinal(active(22))).isEqualTo(11);
            });
  }

  @Test
  void shouldCreateNoStrategyWhenArchiverlessIsDisabled() {
    // given storage ordinals that are configured, to show that only the disabled state counts
    final var config =
        new EngineConfiguration()
            .setArchiverlessEnabled(false)
            .setFixedStorageOrdinals(List.of(11, 22));

    // when
    final var strategies =
        StorageOrdinalRolloverStrategyFactory.getEnabledStrategies(config, clock);

    // then
    assertThat(strategies).isEmpty();
  }

  @Test
  void shouldGiveTheClockToTheStrategy() {
    // given
    final var config =
        new EngineConfiguration()
            .setArchiverlessEnabled(true)
            .setFixedStorageOrdinals(List.of(11, 22));
    final var strategy =
        StorageOrdinalRolloverStrategyFactory.getEnabledStrategies(config, clock).getFirst();
    final var rolloverDelay = FixedStorageOrdinalRolloverStrategy.DEFAULT_ROLLOVER_DELAY.toMillis();

    // when
    now.set(rolloverDelay - 1);
    final var shouldRolloverBeforeDueTime = strategy.shouldRollover(active(11));
    now.set(rolloverDelay);
    final var shouldRolloverAtDueTime = strategy.shouldRollover(active(11));

    // then
    assertThat(shouldRolloverBeforeDueTime).isFalse();
    assertThat(shouldRolloverAtDueTime).isTrue();
  }

  /** A storage ordinal record that the fixed strategy issued, and that became active at time 0. */
  private static StorageOrdinalManagementRecord active(final int storageOrdinal) {
    return new StorageOrdinalManagementRecord()
        .setStorageOrdinal(storageOrdinal)
        .setCreatedAt(0L)
        .setTransitionedAt(0L)
        .setIssuedByStrategy("fixed")
        .setIssuedByStrategyScope("global");
  }
}
