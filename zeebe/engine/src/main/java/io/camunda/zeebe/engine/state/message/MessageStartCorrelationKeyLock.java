/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.message;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.LongProperty;

/** The process instance that holds the message start lock of a tenant. */
public final class MessageStartCorrelationKeyLock extends UnpackedObject implements DbValue {

  private final LongProperty processInstanceKeyProp = new LongProperty("processInstanceKey", -1L);

  public MessageStartCorrelationKeyLock() {
    super(1);
    declareProperty(processInstanceKeyProp);
  }

  public long getProcessInstanceKey() {
    return processInstanceKeyProp.getValue();
  }

  public MessageStartCorrelationKeyLock setProcessInstanceKey(final long processInstanceKey) {
    processInstanceKeyProp.setValue(processInstanceKey);
    return this;
  }
}
