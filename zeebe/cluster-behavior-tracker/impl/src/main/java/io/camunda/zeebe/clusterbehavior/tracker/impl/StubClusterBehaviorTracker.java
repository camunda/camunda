/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.tracker.impl;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.tracker.api.ClusterBehaviorTracker;
import io.camunda.zeebe.clusterbehavior.tracker.api.EnabledBehaviorListener;
import java.util.Objects;

/**
 * A temporary tracker for a broker that has no view of the enabled capabilities yet. It returns the
 * supported set it was given and an empty enabled set. Because the enabled set never grows, it
 * never calls its listeners. Immutable and thread-safe.
 *
 * <p>The enabled set is empty, not the supported set: a broker without a view has no capability
 * enabled. Returning the supported set would let each partition leader enable everything that its
 * binary supports, without any agreement across the cluster.
 */
public final class StubClusterBehaviorTracker implements ClusterBehaviorTracker {

  private final ClusterBehavior supported;

  /**
   * @param supported the capabilities that this binary supports
   */
  public StubClusterBehaviorTracker(final ClusterBehavior supported) {
    this.supported = Objects.requireNonNull(supported, "supported");
  }

  @Override
  public ClusterBehavior supported() {
    return supported;
  }

  @Override
  public ClusterBehavior enabled() {
    return ClusterBehavior.empty();
  }

  @Override
  public void addListener(final EnabledBehaviorListener listener) {
    // the enabled set never grows, so the listener is never called and need not be kept
  }

  @Override
  public void removeListener(final EnabledBehaviorListener listener) {
    // no listener is kept, see addListener
  }
}
