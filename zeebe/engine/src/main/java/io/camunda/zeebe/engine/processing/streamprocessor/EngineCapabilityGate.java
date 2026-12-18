/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.streamprocessor;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import org.jspecify.annotations.NullMarked;

/**
 * Answers whether a capability is enabled on this partition. Code that behaves differently once a
 * capability is enabled asks the gate; it is the only way to ask.
 *
 * <p>The answer is the cluster behavior that the partition committed, as of the partition's
 * position in the log. Ask at the time of use: never keep the answer, and never capture the set
 * when a component is built, as a commit that the partition applies later must be seen by a gate
 * that was created before it.
 *
 * <p>The gate does not depend on a record being processed. It is meant to be called on the stream
 * processor actor: from processors, behavior classes, the engine itself, event appliers and
 * synchronous scheduled tasks. An answer that is read from the state is read through the state that
 * the gate was built with, which is bound to a transaction context, so such a gate must only be
 * used on the thread of that state. Asynchronous scheduled tasks own their state ({@code
 * ScheduledTaskState}) and need a gate that is built on it, see <a
 * href="https://github.com/camunda/camunda/issues/68943">#68943</a>.
 *
 * <p>The behavior version commit (record, intents, applier and processor) is exempt from capability
 * checks, so the gate has no special case for it.
 */
@NullMarked
public interface EngineCapabilityGate {

  /** Whether the capability is enabled on this partition, as of its position in the log. */
  boolean isCapabilityEnabled(CapabilityCatalog capability);

  /**
   * A gate that enables every capability, including the ones that are added to the catalog later,
   * and does not read any state. It is for components that are built without an engine, and for
   * tests that do not care about capabilities.
   */
  static EngineCapabilityGate noop() {
    return NoopEngineCapabilityGate.INSTANCE;
  }

  /** Enables every capability. A class and not a lambda, so that the interface can grow. */
  final class NoopEngineCapabilityGate implements EngineCapabilityGate {

    private static final NoopEngineCapabilityGate INSTANCE = new NoopEngineCapabilityGate();

    private NoopEngineCapabilityGate() {}

    @Override
    public boolean isCapabilityEnabled(final CapabilityCatalog capability) {
      return true;
    }
  }
}
