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

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.engine.processing.streamprocessor.EngineCapabilityGate;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The applier versions are registered with the capability that they need. */
final class EventAppliersCapabilityTest {

  private static final JobIntent INTENT = JobIntent.COMPLETED;
  private final CapabilityCatalog capability = mock(CapabilityCatalog.class);
  private final EventAppliers eventAppliers = new EventAppliers();

  EventAppliersCapabilityTest() {
    eventAppliers.registerEventAppliers(
        mock(MutableProcessingState.class), EngineCapabilityGate.noop());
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
  void shouldStillReplayAGatedVersion() {
    // given
    final var applied = new AtomicInteger();
    final var latest = eventAppliers.getLatestVersion(INTENT);
    eventAppliers.register(
        INTENT, latest + 1, (key, value) -> applied.incrementAndGet(), capability);

    // when a record with the gated version is replayed
    eventAppliers.applyState(1L, INTENT, new JobRecord(), latest + 1);

    // then
    assertThat(applied).hasValue(1);
  }
}
