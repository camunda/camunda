/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.NullMarked;

/**
 * Whether processing runs, and whether a cycle of the {@link HubUpdateScheduler} is due or running.
 * The stream processor lifecycle and the cycles change it from different threads, each in one
 * atomic step, so there is never more than one chain of cycles.
 */
@NullMarked
final class HubWorkflowState {

  private final AtomicReference<State> state = new AtomicReference<>(State.STOPPED);

  /**
   * Processing starts.
   *
   * @return whether to schedule a cycle; not if one is still due, or if a cycle is running
   */
  boolean start() {
    return state.getAndUpdate(State::onStart) == State.STOPPED;
  }

  /** Processing stops; a running cycle ends without scheduling the next. */
  void stop() {
    state.getAndUpdate(State::onStop);
  }

  /**
   * A scheduled cycle is about to run.
   *
   * @return whether it runs; not if processing stopped since it was scheduled
   */
  boolean startProcessingLoop() {
    return state.getAndUpdate(State::onStartProcessingLoop) == State.SCHEDULED;
  }

  /**
   * The running cycle ends.
   *
   * @return whether to schedule the next cycle; not if processing stopped meanwhile, or stopped and
   *     started again, which scheduled a cycle already
   */
  boolean stopProcessingLoop() {
    return state.compareAndSet(State.PROCESSING, State.SCHEDULED);
  }

  /** Whether a cycle runs and processing has not stopped since it started. */
  boolean isInProcessingLoop() {
    return state.get() == State.PROCESSING;
  }

  private enum State {
    /** Processing stopped; no cycle is due. */
    STOPPED,
    /**
     * Processing stopped, but a cycle scheduled before is still due, as a scheduled task survives a
     * pause. It runs if processing starts again first, and does nothing otherwise.
     */
    INTERRUPTED,
    /** Processing runs; the next cycle is scheduled. */
    SCHEDULED,
    /** Processing runs; a cycle runs, and schedules the next one when it ends. */
    PROCESSING;

    private State onStart() {
      return switch (this) {
        case STOPPED, INTERRUPTED -> SCHEDULED;
        case SCHEDULED, PROCESSING -> this;
      };
    }

    private State onStop() {
      return switch (this) {
        case SCHEDULED -> INTERRUPTED;
        case PROCESSING -> STOPPED;
        case STOPPED, INTERRUPTED -> this;
      };
    }

    private State onStartProcessingLoop() {
      return switch (this) {
        case SCHEDULED -> PROCESSING;
        case INTERRUPTED -> STOPPED;
        case STOPPED, PROCESSING -> this;
      };
    }
  }
}
