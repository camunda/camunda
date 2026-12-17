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

/**
 * The gate of the engine. It answers from the cluster behavior that the partition committed, read
 * from the state on each question and never kept: a commit that the partition applies later is seen
 * by the next question. An absent entry means that no capability is committed.
 *
 * <p>It reads through the state it is given, so it must be used on the thread of that state.
 */
public final class EngineCapabilityGateImpl implements EngineCapabilityGate {

  private final ClusterBehaviorState clusterBehaviorState;

  public EngineCapabilityGateImpl(final ClusterBehaviorState clusterBehaviorState) {
    this.clusterBehaviorState = clusterBehaviorState;
  }

  @Override
  public boolean isCapabilityEnabled(final CapabilityCatalog capability) {
    return clusterBehaviorState
        .getCurrentClusterBehavior()
        .toClusterBehavior()
        .isCapabilityEnabled(capability);
  }
}
