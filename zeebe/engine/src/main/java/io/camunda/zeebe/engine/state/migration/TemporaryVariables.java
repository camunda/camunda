/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.migration;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class TemporaryVariables extends MsgpackBufferValue<TemporaryVariables>
    implements DbValue {

  @Binary final RequiredBuffer temporaryVariables = new RequiredBuffer();

  final UnknownProperties unknownProperties = new UnknownProperties();

  public DirectBuffer get() {
    return temporaryVariables.get();
  }

  public void set(final DirectBuffer value) {
    temporaryVariables.set(value);
  }

  @Override
  protected MsgpackCodec<TemporaryVariables> codec() {
    return TemporaryVariablesCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<TemporaryVariables> ops() {
    return TemporaryVariablesOps.INSTANCE;
  }
}
