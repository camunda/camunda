/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.mutable;

import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.engine.state.immutable.ClusterBehaviorState;
import org.jspecify.annotations.NullMarked;

@NullMarked
public interface MutableClusterBehaviorState extends ClusterBehaviorState {

  /**
   * Stores the given cluster behavior as the committed one, as is: it replaces the stored entry
   * without comparing the two. The value is copied, not parsed, so properties that a newer binary
   * added to it are kept.
   *
   * <p>Whether a cluster behavior may be committed is decided before the event that applies it.
   */
  void setCurrentClusterBehavior(ClusterBehaviorValue clusterBehavior);
}
