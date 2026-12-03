/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.broker.request;

import io.camunda.zeebe.broker.client.api.dto.BrokerExecuteCommand;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.comment.CommentRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommentIntent;
import org.agrona.DirectBuffer;

public final class BrokerCreateCommentRequest extends BrokerExecuteCommand<CommentRecord> {

  private final CommentRecord requestDto = new CommentRecord();

  public BrokerCreateCommentRequest() {
    super(ValueType.COMMENT, CommentIntent.CREATE);
  }

  public BrokerCreateCommentRequest setProcessInstanceKey(final long processInstanceKey) {
    request.setPartitionId(Protocol.decodePartitionId(processInstanceKey));
    requestDto.setProcessInstanceKey(processInstanceKey);
    return this;
  }

  public BrokerCreateCommentRequest setContent(final String content) {
    requestDto.setContent(content);
    return this;
  }

  @Override
  public CommentRecord getRequestWriter() {
    return requestDto;
  }

  @Override
  protected CommentRecord toResponseDto(final DirectBuffer buffer) {
    final CommentRecord responseDto = new CommentRecord();
    responseDto.wrap(buffer);
    return responseDto;
  }
}
