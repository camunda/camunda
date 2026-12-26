/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.engine.processing.streamprocessor.EngineCapabilityGate;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The applier version that is offered for writing depends on the capabilities that are enabled. */
final class EventAppliersCapabilityTest {

  private static final JobIntent INTENT = JobIntent.COMPLETED;
  private final CapabilityCatalog capability = mock(CapabilityCatalog.class);
  private final AtomicBoolean enabled = new AtomicBoolean();
  private final EngineCapabilityGate gate = asked -> enabled.get();
  private final EventAppliers eventAppliers = new EventAppliers();

  EventAppliersCapabilityTest() {
    when(capability.getValue()).thenReturn(3);
    eventAppliers.registerEventAppliers(mock(MutableProcessingState.class), gate);
  }

  @Test
  void shouldOfferTheHighestVersionOfAnIntentThatHasNoGate() {
    // given
    final var latest = eventAppliers.getLatestVersion(INTENT);
    eventAppliers.register(INTENT, latest + 1, (key, value) -> {});

    // then
    assertThat(eventAppliers.getLatestVersion(INTENT)).isEqualTo(latest + 1);
  }

  @Test
  void shouldSkipAGatedVersionWhileItsCapabilityIsDisabled() {
    // given
    final var latest = eventAppliers.getLatestVersion(INTENT);
    eventAppliers.register(INTENT, latest + 1, (key, value) -> {}, capability);

    // then
    assertThat(eventAppliers.getLatestVersion(INTENT)).isEqualTo(latest);
  }

  @Test
  void shouldOfferAGatedVersionOnceItsCapabilityIsEnabled() {
    // given a gate that was given before the capability was enabled
    final var latest = eventAppliers.getLatestVersion(INTENT);
    eventAppliers.register(INTENT, latest + 1, (key, value) -> {}, capability);
    assertThat(eventAppliers.getLatestVersion(INTENT)).isEqualTo(latest);

    // when
    enabled.set(true);

    // then
    assertThat(eventAppliers.getLatestVersion(INTENT)).isEqualTo(latest + 1);
  }

  @Test
  void shouldRequireTheCapabilityOfAVersion() {
    // given
    final var latest = eventAppliers.getLatestVersion(INTENT);

    // then
    assertThatThrownBy(() -> eventAppliers.register(INTENT, latest + 1, (key, value) -> {}, null))
        .isInstanceOf(NullPointerException.class)
        .hasMessage("Capability must not be null");
  }

  @Test
  void shouldStillReplayAGatedVersionThatIsDisabled() {
    // given
    final var applied = new AtomicInteger();
    final var latest = eventAppliers.getLatestVersion(INTENT);
    eventAppliers.register(
        INTENT, latest + 1, (key, value) -> applied.incrementAndGet(), capability);

    // when a record with the gated version is replayed while the capability is disabled
    eventAppliers.applyState(1L, INTENT, new JobRecord(), latest + 1);

    // then
    assertThat(applied).hasValue(1);
  }
}
