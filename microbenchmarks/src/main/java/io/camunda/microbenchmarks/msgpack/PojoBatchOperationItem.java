/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.microbenchmarks.msgpack;

import io.camunda.zeebe.msgpack.Recyclable;
import io.camunda.zeebe.msgpack.pojo.UnknownProperties;
import io.camunda.zeebe.msgpack.pojo.annotation.MsgpackObject;

@MsgpackObject
public final class PojoBatchOperationItem implements Recyclable {
  long itemKey = -1L;
  long processInstanceKey = -1L;
  long rootProcessInstanceKey = -1L;
  int storageOrdinal;
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public void reset() {
    PojoBatchOperationItemOps.INSTANCE.reset(this);
  }
}
