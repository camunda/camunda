/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.distribution;

import io.camunda.zeebe.engine.state.distribution.DistributionReference;
import io.camunda.zeebe.stream.api.records.TypedRecord;

/**
 * Whether a receiving partition defers completing the work a distributed command starts there, see
 * {@link CommandDistributionBehavior#acknowledgeCommand(TypedRecord, Deferral)}. Never stored: the
 * behavior derives the stored identity of the work, a {@link DistributionReference}, from it and
 * the command.
 *
 * <p>The reference key is the feature's identifier of the deferred work; the same reference key for
 * the same command means the same work. A class rather than a record so that {@link #of} is the
 * only way to create a deferral and a negative reference key cannot be constructed.
 */
public final class Deferral {

  private static final Deferral NONE = new Deferral(-1L);

  private final long referenceKey;

  private Deferral(final long referenceKey) {
    this.referenceKey = referenceKey;
  }

  /**
   * Returns a deferral of the work with the given reference key. A receiver defers only work that
   * is still running after processing, see {@link
   * CommandDistributionBehavior#completeDeferral(io.camunda.zeebe.protocol.record.ValueType,
   * io.camunda.zeebe.protocol.record.intent.Intent, long)}.
   *
   * @throws IllegalArgumentException if the reference key is negative
   */
  public static Deferral of(final long referenceKey) {
    if (referenceKey < 0) {
      throw new IllegalArgumentException(
          "Expected a non-negative reference key, but got %d".formatted(referenceKey));
    }
    return new Deferral(referenceKey);
  }

  /** Returns that the partition does not defer. */
  public static Deferral none() {
    return NONE;
  }

  /** Returns the feature's identifier of the deferred work, or a negative value for none. */
  public long referenceKey() {
    return referenceKey;
  }

  /** Returns whether this is {@link #none()}. */
  public boolean isNone() {
    return referenceKey < 0;
  }
}
