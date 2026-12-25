/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.streamprocessor;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.engine.state.immutable.ClusterBehaviorState;
import org.jspecify.annotations.NullMarked;

/**
 * The gate of the engine. It answers from the cluster behavior that the partition committed, read
 * from the state on each question and never kept: a commit that the partition applies later is seen
 * by the next question. An absent entry means that no capability is committed.
 *
 * <p>It reads through the state it is given, so it must be used on the thread of that state.
 *
 * <p>In 8.11 every capability is enabled and the answer does not depend on the state: {@link
 * #isCapabilityEnabled(CapabilityCatalog)} returns {@code true}, and the answer from the state is
 * kept in {@link #isEnabledInState(CapabilityCatalog)}, which production code does not use yet.
 */
@NullMarked
public final class EngineCapabilityGateImpl implements EngineCapabilityGate {

  private final ClusterBehaviorState clusterBehaviorState;

  public EngineCapabilityGateImpl(final ClusterBehaviorState clusterBehaviorState) {
    this.clusterBehaviorState = clusterBehaviorState;
  }

  /**
   * Whether the capability is enabled. This is the one place that decides where the answer comes
   * from: 8.12 switches it to the partition state by returning {@link
   * #isEnabledInState(CapabilityCatalog)} instead of {@code true}.
   */
  @Override
  public boolean isCapabilityEnabled(final CapabilityCatalog capability) {
    // catalog independent on purpose: it includes the capabilities that are added later
    return true;
  }

  /**
   * Whether the partition committed the capability, as of its position in the log. An absent entry
   * means that no capability is committed.
   */
  boolean isEnabledInState(final CapabilityCatalog capability) {
    return clusterBehaviorState
        .getCurrentClusterBehavior()
        .toClusterBehavior()
        .isCapabilityEnabled(capability);
  }
}
