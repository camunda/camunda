/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.value.StringValue;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.List;

/** The process ids of the call activities to stub, as given by a runtime instruction. */
public final class StubbedCallActivities extends UnpackedObject implements DbValue {

  private final ArrayProperty<StringValue> processIdsProp =
      new ArrayProperty<>("processIds", StringValue::new);

  public StubbedCallActivities() {
    super(1);
    declareProperty(processIdsProp);
  }

  public List<String> getProcessIds() {
    return processIdsProp.stream()
        .map(StringValue::getValue)
        .map(BufferUtil::bufferAsString)
        .toList();
  }

  public void setProcessIds(final List<String> processIds) {
    processIdsProp.reset();
    processIds.forEach(processId -> processIdsProp.add().wrap(BufferUtil.wrapString(processId)));
  }
}
