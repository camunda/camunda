/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.distribution;

import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.stream.api.records.TypedRecord;

/** The work of a distributed command, identified by its command and the feature's reference key. */
public record DistributionReference(ValueType valueType, Intent intent, String referenceKey) {

  public static DistributionReference of(
      final ValueType valueType, final Intent intent, final long referenceKey) {
    return new DistributionReference(valueType, intent, Long.toString(referenceKey));
  }

  /** Returns the reference of the given distributed command's work. */
  public static DistributionReference of(final TypedRecord<?> command, final long referenceKey) {
    return of(command.getValueType(), command.getIntent(), referenceKey);
  }

  /**
   * Returns the work's id in the deferral and reference column families, built from protocol
   * numbers so that renaming an enum cannot orphan a deferral or reference.
   *
   * <p><b>WARNING: CHANGING THIS FORMAT IS A BREAKING CHANGE.</b> The id is persisted as the
   * RocksDB key of {@code COMMAND_DISTRIBUTION_DEFERRED_BY_DEFERRAL_ID} and {@code
   * COMMAND_DISTRIBUTION_REFERENCED_BY_REFERENCE_ID} and as the value of {@code
   * COMMAND_DISTRIBUTION_DEFERRED_BY_DISTRIBUTION_KEY} and {@code
   * COMMAND_DISTRIBUTION_REFERENCED_BY_DISTRIBUTION_KEY}, and replayed state depends on it. A new
   * format no longer finds deferrals and references written with the old one: their distributions
   * never complete. Changing it requires a state migration. {@code DistributionReferenceTest} pins
   * the format.
   */
  public String toId() {
    return valueType.value() + ":" + intent.value() + ":" + referenceKey;
  }
}
