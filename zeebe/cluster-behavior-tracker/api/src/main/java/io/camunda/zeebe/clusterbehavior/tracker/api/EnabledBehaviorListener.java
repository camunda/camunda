/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.tracker.api;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;

/** Called by the {@link ClusterBehaviorTracker} when the enabled set grows. */
@FunctionalInterface
public interface EnabledBehaviorListener {

  /**
   * @param enabled the grown enabled set. A consumer can treat the call as a trigger and read the
   *     state it needs when its own task runs.
   */
  void onEnabledGrown(ClusterBehavior enabled);
}
