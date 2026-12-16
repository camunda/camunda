/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.clusterbehavior;

import io.camunda.zeebe.clusterbehavior.encoding.ClusterBehaviorValue;
import io.camunda.zeebe.db.DbValue;
import org.agrona.DirectBuffer;
import org.agrona.MutableDirectBuffer;
import org.jspecify.annotations.NullMarked;

/**
 * The stored cluster behavior. It is stored as the bytes of {@link ClusterBehaviorValue}, without a
 * layout of its own, so the state holds what the record carries.
 */
@NullMarked
final class DbClusterBehavior implements DbValue {

  private final ClusterBehaviorValue value = new ClusterBehaviorValue();

  ClusterBehaviorValue value() {
    return value;
  }

  @Override
  public void wrap(final DirectBuffer buffer, final int offset, final int length) {
    value.wrap(buffer, offset, length);
  }

  @Override
  public int getLength() {
    return value.getLength();
  }

  @Override
  public int write(final MutableDirectBuffer buffer, final int offset) {
    return value.write(buffer, offset);
  }
}
