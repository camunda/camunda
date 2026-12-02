/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.tracker.api;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;

/**
 * The capabilities that this broker supports, and the broker's local view of the capabilities that
 * are enabled in the cluster. One instance per broker. Thread-safe; no method blocks or throws.
 */
public interface ClusterBehaviorTracker {

  /** The capabilities that this binary supports. Fixed for the lifetime of the broker. */
  ClusterBehavior supported();

  /**
   * The broker's local view of the enabled capabilities. Never null; a broker without a view
   * returns the empty set. The view only grows. It can be ahead of the engine state of a partition,
   * so gates read the engine state, never this.
   */
  ClusterBehavior enabled();

  /**
   * Calls the listener each time the enabled set grows, after the grown set is on disk. It is not
   * called at registration: register first, then read {@link #enabled()}, so that no growth is
   * missed. Calls can skip intermediate sets. The tracker calls listeners on its own thread, so a
   * listener must not block; the engine moves the work to its own actor. The tracker catches and
   * logs an exception that a listener throws.
   */
  void addListener(EnabledBehaviorListener listener);

  /** Stops calling the listener. Does nothing if the listener was not added. */
  void removeListener(EnabledBehaviorListener listener);
}
