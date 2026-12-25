/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class IncidentKey extends MsgpackBufferValue<IncidentKey> implements DbValue {

  @Key("key")
  final RequiredLong keyProp = new RequiredLong();

  final UnknownProperties unknownProperties = new UnknownProperties();

  public long get() {
    return keyProp.get();
  }

  public void set(final long key) {
    keyProp.set(key);
  }

  @Override
  protected MsgpackCodec<IncidentKey> codec() {
    return IncidentKeyCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<IncidentKey> ops() {
    return IncidentKeyOps.INSTANCE;
  }
}
