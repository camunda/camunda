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
import java.util.ArrayList;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class AwaitProcessInstanceResultMetadata
    extends MsgpackBufferValue<AwaitProcessInstanceResultMetadata> implements DbValue {

  long requestId = -1;
  int requestStreamId = -1;
  final List<DirectBuffer> fetchVariables = new ArrayList<>();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public long getRequestId() {
    return requestId;
  }

  public AwaitProcessInstanceResultMetadata setRequestId(final long requestId) {
    this.requestId = requestId;
    return this;
  }

  public int getRequestStreamId() {
    return requestStreamId;
  }

  public AwaitProcessInstanceResultMetadata setRequestStreamId(final int requestStreamId) {
    this.requestStreamId = requestStreamId;
    return this;
  }

  public List<DirectBuffer> fetchVariables() {
    return fetchVariables;
  }

  /** The variables are referenced, not copied. */
  public AwaitProcessInstanceResultMetadata setFetchVariables(
      final Iterable<DirectBuffer> variables) {
    fetchVariables.clear();
    variables.forEach(variable -> fetchVariables.add(new UnsafeBuffer(variable)));
    return this;
  }

  @Override
  protected MsgpackCodec<AwaitProcessInstanceResultMetadata> codec() {
    return AwaitProcessInstanceResultMetadataCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<AwaitProcessInstanceResultMetadata> ops() {
    return AwaitProcessInstanceResultMetadataOps.INSTANCE;
  }
}
