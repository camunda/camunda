/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.immutable;

import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import org.jspecify.annotations.NullMarked;

/**
 * The cluster behavior that the partition committed: the capabilities that are active as of its
 * position in the log, and the behavior version.
 *
 * <p>Read it from the state at the time of use, never keep it when a component is built.
 */
@NullMarked
public interface ClusterBehaviorState {

  /**
   * Returns the committed cluster behavior, as it is stored. The caller owns the returned value: it
   * stays valid after later reads and writes of the state.
   *
   * <p>An absent entry reads as a default value: no capability is active and the behavior version
   * is unknown. Properties that a newer binary stored are part of the returned value.
   */
  ClusterBehaviorValue getCurrentClusterBehavior();
}
