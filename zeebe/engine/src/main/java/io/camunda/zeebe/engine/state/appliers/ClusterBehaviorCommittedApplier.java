/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import io.camunda.zeebe.engine.state.TypedEventApplier;
import io.camunda.zeebe.engine.state.mutable.MutableClusterBehaviorState;
import io.camunda.zeebe.protocol.impl.record.value.clusterbehavior.ClusterBehaviorRecord;
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;

/**
 * Stores the committed cluster behavior, as the event carries it.
 *
 * <p>Whether a commit makes sense is decided before the event is written, so this applier does not
 * compare the event with what is stored and does not read the catalog or the configuration of this
 * binary: replaying the same event on any binary gives the same state. The value is stored as is,
 * so capabilities and properties that a newer binary added to it are kept.
 *
 * <p>This applier must not change after release: a change is a new version of it.
 */
public final class ClusterBehaviorCommittedApplier
    implements TypedEventApplier<ClusterBehaviorIntent, ClusterBehaviorRecord> {

  private final MutableClusterBehaviorState clusterBehaviorState;

  public ClusterBehaviorCommittedApplier(final MutableClusterBehaviorState clusterBehaviorState) {
    this.clusterBehaviorState = clusterBehaviorState;
  }

  @Override
  public void applyState(final long key, final ClusterBehaviorRecord value) {
    clusterBehaviorState.setCurrentClusterBehavior(value.getClusterBehavior());
  }
}
