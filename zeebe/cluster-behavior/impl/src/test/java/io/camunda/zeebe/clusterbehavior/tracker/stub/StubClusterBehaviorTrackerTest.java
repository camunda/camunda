/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.tracker.stub;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class StubClusterBehaviorTrackerTest {

  private static final ClusterBehavior SUPPORTED =
      ClusterBehavior.of(new SemanticVersion(8, 11, 0, null, null), CapabilityCatalog.values());

  private final StubClusterBehaviorTracker tracker = new StubClusterBehaviorTracker(SUPPORTED);

  @Test
  void shouldReturnTheSupportedSetItWasGiven() {
    // when
    final var supported = tracker.supported();

    // then
    assertThat(supported).isSameAs(SUPPORTED);
  }

  @Test
  void shouldReturnAnEmptyEnabledSet() {
    // when
    final var enabled = tracker.enabled();

    // then
    assertThat(enabled).isEqualTo(ClusterBehavior.empty());
    // equals ignores the behavior version, so this tells the empty set apart from the supported
    // set while the catalog has no entries
    assertThat(enabled.behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
  }

  @Test
  void shouldNotCallListenerWhenItIsAdded() {
    // given
    final var calls = new AtomicInteger();

    // when
    tracker.addListener(enabled -> calls.incrementAndGet());

    // then
    assertThat(calls).hasValue(0);
  }
}
