/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.streamprocessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.engine.state.immutable.ClusterBehaviorState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.util.SemanticVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@ExtendWith(ProcessingStateExtension.class)
final class EngineCapabilityGateTest {

  /**
   * The failure message of the assertions that only hold in 8.11, where {@code isCapabilityEnabled}
   * answers true without reading the state. These tests are named "In811".
   */
  static final String REMOVE_IN_8_12 =
      "This test only holds in 8.11, where isCapabilityEnabled always answers true. Remove it in"
          + " 8.12, when isCapabilityEnabled answers from the state: the tests of isEnabledInState"
          + " then call isCapabilityEnabled, and isEnabledInState is replaced by it.";

  private static final SemanticVersion V_8_11 = new SemanticVersion(8, 11, 0, null, null);

  private MutableProcessingState processingState;

  @Test
  void shouldReadAnAbsentEntryAsNoCapabilityEnabled() {
    // given
    final var gate = new EngineCapabilityGateImpl(processingState.getClusterBehaviorState());

    // then
    assertThat(gate.isEnabledInState(mockCapability(0))).isFalse();
    assertThat(gate.isEnabledInState(mockCapability(70))).isFalse();
  }

  @Test
  void shouldSeeACommitThatIsAppliedAfterTheGateWasCreated() {
    // given
    final var gate = new EngineCapabilityGateImpl(processingState.getClusterBehaviorState());
    assertThat(gate.isEnabledInState(mockCapability(3))).isFalse();

    // when
    processingState
        .getClusterBehaviorState()
        .setCurrentClusterBehavior(
            ClusterBehaviorValue.fromClusterBehavior(ClusterBehavior.ofOrdinals(V_8_11, 0, 3, 70)));

    // then
    assertThat(gate.isEnabledInState(mockCapability(0))).isTrue();
    assertThat(gate.isEnabledInState(mockCapability(3))).isTrue();
    assertThat(gate.isEnabledInState(mockCapability(70))).isTrue();
    assertThat(gate.isEnabledInState(mockCapability(1))).isFalse();
    assertThat(gate.isEnabledInState(mockCapability(71))).isFalse();
  }

  @ParameterizedTest(allowZeroInvocations = true)
  @EnumSource(CapabilityCatalog.class)
  void shouldEnableEveryCapabilityOfTheCatalogWithoutReadingTheStateIn811(
      final CapabilityCatalog capability) {
    // given a state that did not commit anything
    final var gate = new EngineCapabilityGateImpl(processingState.getClusterBehaviorState());

    // then
    assertThat(gate.isCapabilityEnabled(capability)).as(REMOVE_IN_8_12).isTrue();
  }

  @Test
  void shouldEnableACapabilityThatIsNotInTheCatalogYetIn811() {
    // given a state that must not be read in 8.11
    final var state = mock(ClusterBehaviorState.class);
    final var gate = new EngineCapabilityGateImpl(state);

    // then
    assertThat(gate.isCapabilityEnabled(mockCapability(1_000))).as(REMOVE_IN_8_12).isTrue();
    verifyNoInteractions(state);
  }

  @ParameterizedTest(allowZeroInvocations = true)
  @EnumSource(CapabilityCatalog.class)
  void shouldEnableEveryCapabilityOfTheCatalogWithNoop(final CapabilityCatalog capability) {
    assertThat(EngineCapabilityGate.noop().isCapabilityEnabled(capability)).isTrue();
  }

  @Test
  void shouldEnableACapabilityThatIsNotInTheCatalogYetWithNoop() {
    // given a capability that a later version adds to the catalog
    final var capability = mockCapability(1_000);

    // then
    assertThat(EngineCapabilityGate.noop().isCapabilityEnabled(capability)).isTrue();
  }

  /** The catalog has no entry to use yet: a stub with the given ordinal stands in for one. */
  static CapabilityCatalog mockCapability(final int ordinal) {
    final var capability = mock(CapabilityCatalog.class);
    when(capability.getValue()).thenReturn(ordinal);
    return capability;
  }
}
