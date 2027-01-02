/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.impl.state;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public class NextValue extends MsgpackBufferValue<NextValue> implements DbValue {
  final RequiredLong nextValue = new RequiredLong();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public void set(final long value) {
    if (value < 0) {
      throw new IllegalArgumentException(
          "Invalid value: expected positive number, but got " + value);
    }
    nextValue.set(value);
  }

  public long get() {
    return nextValue.get();
  }

  @Override
  protected MsgpackCodec<NextValue> codec() {
    return NextValueCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<NextValue> ops() {
    return NextValueOps.INSTANCE;
  }
}
