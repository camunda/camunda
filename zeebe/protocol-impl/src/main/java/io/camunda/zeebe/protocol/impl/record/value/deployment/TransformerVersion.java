/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.deployment;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.zeebe.msgpack.pojo.*;
import org.jspecify.annotations.NullMarked;

/** A single (slotId, version) pair persisted inside the transformer-versions array. */
@JsonIgnoreProperties("length")
@MsgpackObject
@NullMarked
public final class TransformerVersion extends MsgpackBufferValue<TransformerVersion> {
  final RequiredInt slotId = new RequiredInt();
  final RequiredInt version = new RequiredInt();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public int getSlotId() {
    return slotId.get();
  }

  public TransformerVersion setSlotId(final int slotId) {
    this.slotId.set(slotId);
    return this;
  }

  public int getVersion() {
    return version.get();
  }

  public TransformerVersion setVersion(final int version) {
    this.version.set(version);
    return this;
  }

  @Override
  protected MsgpackCodec<TransformerVersion> codec() {
    return TransformerVersionCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<TransformerVersion> ops() {
    return TransformerVersionOps.INSTANCE;
  }
}
