/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

/**
 * Tracks the net change of activatable job entries written by {@link DbJobState}, so the engine can
 * add it to the activatable jobs gauge once the batch that wrote it is committed.
 *
 * <p>Tracking is off until {@link #startTracking()} is called, so writes that are not tracked (for
 * example replay on followers) perform no extra reads. Not thread-safe: only use it from the
 * stream-processing actor.
 */
public final class ActivatableJobsTracker {

  private boolean tracking = false;
  private long uncommittedDelta = 0;

  public void startTracking() {
    tracking = true;
  }

  public boolean isTracking() {
    return tracking;
  }

  void entryAdded() {
    uncommittedDelta++;
  }

  void entryRemoved() {
    uncommittedDelta--;
  }

  /**
   * Returns the net change since the previous call and resets it to zero. The change is not
   * committed yet: the caller must apply it only once the transaction that made the writes is
   * committed.
   */
  public long takeUncommittedDelta() {
    final long delta = uncommittedDelta;
    uncommittedDelta = 0;
    return delta;
  }
}
