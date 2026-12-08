/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metrics;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.metrics.PendingInstances.PendingInstance;
import io.camunda.zeebe.protocol.Protocol;
import java.util.List;
import org.junit.jupiter.api.Test;

class PendingInstancesTest {

  private final PendingInstances pending = new PendingInstances(InstanceSampler.everyInstance());

  @Test
  void shouldReturnTheOldestKeysUpToTheLimit() {
    // given
    for (int i = 1; i <= 10; i++) {
      pending.recordStart(key(i), i);
    }

    // when - then
    assertThat(pending.oldestKeys(3)).containsExactly(key(1), key(2), key(3));
    assertThat(pending.oldestKeys(100)).hasSize(10);
  }

  @Test
  void shouldOnlyAddInstancesSelectedBySampler() {
    // given
    final var sampled = new PendingInstances(new InstanceSampler(10));

    // when
    for (int i = 1; i <= 100; i++) {
      sampled.recordStart(key(i), i);
    }

    // then - the 1st, 11th, 21st, ... instance
    assertThat(sampled.size()).isEqualTo(10);
    assertThat(sampled.oldestKeys(100))
        .containsExactly(
            key(1), key(11), key(21), key(31), key(41), key(51), key(61), key(71), key(81),
            key(91));
  }

  @Test
  void shouldRemoveAndReturnAvailableInstances() {
    // given
    for (int i = 1; i <= 5; i++) {
      pending.recordStart(key(i), i * 10L);
    }

    // when
    final var removed = pending.removeAvailable(List.of(key(2), key(4), key(99)));

    // then
    assertThat(removed)
        .containsExactly(new PendingInstance(key(2), 20), new PendingInstance(key(4), 40));
    assertThat(pending.oldestKeys(10)).containsExactly(key(1), key(3), key(5));
  }

  @Test
  void shouldRemoveInstancesOlderThanTheMaxAgeRegardlessOfOrder() {
    // given - the response of an older instance arrived after a newer one
    pending.recordStart(key(1), 900);
    pending.recordStart(key(2), 100);
    pending.recordStart(key(3), 950);

    // when
    final var removed = pending.removeOlderThan(1000, 500);

    // then
    assertThat(removed).containsExactly(new PendingInstance(key(2), 100));
    assertThat(pending.oldestKeys(10)).containsExactly(key(1), key(3));
  }

  @Test
  void shouldKeepInstancesExactlyAtTheMaxAge() {
    // given
    pending.recordStart(key(1), 500);

    // when - then
    assertThat(pending.removeOlderThan(1000, 500)).isEmpty();
    assertThat(pending.size()).isEqualTo(1);
  }

  private static long key(final int sequence) {
    return Protocol.encodePartitionId(1, sequence);
  }
}
