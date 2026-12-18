/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.microbenchmarks.msgpack;

import io.camunda.zeebe.msgpack.pojo.MsgpackBufferValue;
import io.camunda.zeebe.msgpack.pojo.MsgpackCodec;
import io.camunda.zeebe.msgpack.pojo.MsgpackOps;
import io.camunda.zeebe.msgpack.pojo.RequiredLong;
import io.camunda.zeebe.msgpack.pojo.UnknownProperties;
import io.camunda.zeebe.msgpack.pojo.annotation.MsgpackObject;
import java.util.ArrayList;
import java.util.List;

@MsgpackObject
public final class PojoBatchOperationChunk extends MsgpackBufferValue<PojoBatchOperationChunk> {
  final RequiredLong batchOperationKey = new RequiredLong();
  int storageOrdinal;
  final List<PojoBatchOperationItem> items = new ArrayList<>();
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  protected MsgpackCodec<PojoBatchOperationChunk> codec() {
    return PojoBatchOperationChunkCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<PojoBatchOperationChunk> ops() {
    return PojoBatchOperationChunkOps.INSTANCE;
  }
}
