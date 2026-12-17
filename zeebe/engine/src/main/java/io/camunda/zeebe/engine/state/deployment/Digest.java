/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.deployment;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class Digest extends MsgpackBufferValue<Digest> implements DbValue {
  @Binary final RequiredBuffer digest = new RequiredBuffer();

  final UnknownProperties unknownProperties = new UnknownProperties();

  public DirectBuffer get() {
    return digest.get();
  }

  public Digest set(final DirectBuffer digest) {
    this.digest.set(digest);
    return this;
  }

  @Override
  protected MsgpackCodec<Digest> codec() {
    return DigestCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<Digest> ops() {
    return DigestOps.INSTANCE;
  }
}
