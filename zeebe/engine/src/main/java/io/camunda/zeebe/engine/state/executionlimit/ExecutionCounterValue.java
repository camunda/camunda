/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.executionlimit;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;

final class ExecutionCounterValue extends UnpackedObject implements DbValue {

  private final LongProperty count = new LongProperty("count", 0L);
  private final LongProperty lastBreach = new LongProperty("lastBreach", 0L);
  private final IntegerProperty unresolved = new IntegerProperty("unresolved", 0);

  ExecutionCounterValue() {
    super(3);
    declareProperty(count).declareProperty(lastBreach).declareProperty(unresolved);
  }

  void increment() {
    count.setValue(count.getValue() + 1);
  }

  void markBreach() {
    lastBreach.setValue(count.getValue());
    addOpenIncident();
  }

  void addOpenIncident() {
    unresolved.setValue(unresolved.getValue() + 1);
  }

  boolean clearBreach() {
    if (unresolved.getValue() == 0) {
      return false;
    }
    unresolved.setValue(unresolved.getValue() - 1);
    return true;
  }

  boolean hasNoActivationsOrIncidents() {
    return count.getValue() == 0 && unresolved.getValue() == 0;
  }

  ActivationCount snapshot() {
    return new ActivationCount(count.getValue(), lastBreach.getValue(), unresolved.getValue());
  }
}
