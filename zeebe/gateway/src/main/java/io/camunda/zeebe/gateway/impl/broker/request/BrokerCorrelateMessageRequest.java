/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.broker.request;

import io.camunda.zeebe.broker.client.api.RequestDispatchStrategy;
import io.camunda.zeebe.broker.client.api.dto.BrokerExecuteCommand;
import io.camunda.zeebe.gateway.impl.broker.PublishMessageDispatchStrategy;
import io.camunda.zeebe.gateway.validation.VariableNameLengthValidator;
import io.camunda.zeebe.gateway.validation.VariableNameLimits;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageCorrelationRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.MessageCorrelationIntent;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.util.Optional;
import org.agrona.DirectBuffer;

public final class BrokerCorrelateMessageRequest
    extends BrokerExecuteCommand<MessageCorrelationRecord> {

  private final MessageCorrelationRecord requestDto = new MessageCorrelationRecord();
  private final PublishMessageDispatchStrategy dispatchStrategy;
  private final VariableNameLimits variableNameLimits;

  public BrokerCorrelateMessageRequest(final String messageName, final String correlationKey) {
    this(messageName, correlationKey, VariableNameLimits.DEFAULT);
  }

  public BrokerCorrelateMessageRequest(
      final String messageName,
      final String correlationKey,
      final VariableNameLimits variableNameLimits) {
    super(ValueType.MESSAGE_CORRELATION, MessageCorrelationIntent.CORRELATE);
    requestDto.setName(messageName).setCorrelationKey(correlationKey);
    dispatchStrategy = new PublishMessageDispatchStrategy(correlationKey);
    this.variableNameLimits = variableNameLimits;
  }

  public BrokerCorrelateMessageRequest setVariables(final DirectBuffer variables) {
    VariableNameLengthValidator.validateVariableNameLength(variables, variableNameLimits);
    requestDto.setVariables(variables);
    return this;
  }

  public BrokerCorrelateMessageRequest setTenantId(final String tenantId) {
    requestDto.setTenantId(tenantId);
    return this;
  }

  public BrokerCorrelateMessageRequest setBusinessId(final String businessId) {
    requestDto.setBusinessId(businessId != null ? businessId : "");
    return this;
  }

  @Override
  public BufferWriter getRequestWriter() {
    return requestDto;
  }

  @Override
  protected MessageCorrelationRecord toResponseDto(final DirectBuffer buffer) {
    final MessageCorrelationRecord responseDto = new MessageCorrelationRecord();
    responseDto.wrap(buffer);
    return responseDto;
  }

  @Override
  public Optional<RequestDispatchStrategy> requestDispatchStrategy() {
    return Optional.of(dispatchStrategy);
  }
}
