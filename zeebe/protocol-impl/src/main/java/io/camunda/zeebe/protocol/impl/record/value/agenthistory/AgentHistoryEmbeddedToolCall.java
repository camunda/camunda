/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.agenthistory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.DocumentProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.value.ObjectValue;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.record.value.AgentHistoryRecordValue.AgentHistoryDocumentEntryValue;
import io.camunda.zeebe.protocol.record.value.AgentHistoryRecordValue.AgentHistoryEmbeddedToolCallValue;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.List;
import java.util.Map;

@JsonIgnoreProperties({"encodedLength", "empty"})
public final class AgentHistoryEmbeddedToolCall extends ObjectValue
    implements AgentHistoryEmbeddedToolCallValue {

  private final StringProperty toolCallIdProp = new StringProperty("toolCallId", "");
  private final StringProperty toolNameProp = new StringProperty("toolName", "");
  private final StringProperty elementIdProp = new StringProperty("elementId", "");
  private final DocumentProperty argumentsProp = new DocumentProperty("arguments");
  private final ArrayProperty<AgentHistoryDocumentEntry> argumentDocumentsProp =
      new ArrayProperty<>("argumentDocuments", AgentHistoryDocumentEntry::new);

  public AgentHistoryEmbeddedToolCall() {
    super(5);
    declareProperty(toolCallIdProp)
        .declareProperty(toolNameProp)
        .declareProperty(elementIdProp)
        .declareProperty(argumentsProp)
        .declareProperty(argumentDocumentsProp);
  }

  @Override
  public String getToolCallId() {
    return BufferUtil.bufferAsString(toolCallIdProp.getValue());
  }

  public AgentHistoryEmbeddedToolCall setToolCallId(final String toolCallId) {
    toolCallIdProp.setValue(toolCallId);
    return this;
  }

  @Override
  public String getToolName() {
    return BufferUtil.bufferAsString(toolNameProp.getValue());
  }

  public AgentHistoryEmbeddedToolCall setToolName(final String toolName) {
    toolNameProp.setValue(toolName);
    return this;
  }

  @Override
  public String getElementId() {
    return BufferUtil.bufferAsString(elementIdProp.getValue());
  }

  public AgentHistoryEmbeddedToolCall setElementId(final String elementId) {
    elementIdProp.setValue(elementId);
    return this;
  }

  @Override
  public Map<String, Object> getArguments() {
    return MsgPackConverter.convertToMap(argumentsProp.getValue());
  }

  public AgentHistoryEmbeddedToolCall setArguments(final Map<String, Object> arguments) {
    argumentsProp.setValue(BufferUtil.wrapArray(MsgPackConverter.convertToMsgPack(arguments)));
    return this;
  }

  @Override
  public List<AgentHistoryDocumentEntryValue> getArgumentDocuments() {
    return argumentDocumentsProp.stream()
        .map(
            element -> {
              final var copy = new AgentHistoryDocumentEntry();
              copy.copy(element);
              return (AgentHistoryDocumentEntryValue) copy;
            })
        .toList();
  }

  public AgentHistoryEmbeddedToolCall setArgumentDocuments(
      final List<? extends AgentHistoryDocumentEntryValue> argumentDocuments) {
    argumentDocumentsProp.reset();
    for (final var item : argumentDocuments) {
      argumentDocumentsProp.add().copy(item);
    }
    return this;
  }

  public AgentHistoryEmbeddedToolCall addArgumentDocument(
      final AgentHistoryDocumentEntry argumentDocument) {
    argumentDocumentsProp.add().copy(argumentDocument);
    return this;
  }

  public void copy(final AgentHistoryEmbeddedToolCallValue other) {
    setToolCallId(other.getToolCallId());
    setToolName(other.getToolName());
    setElementId(other.getElementId());
    setArguments(other.getArguments());
    setArgumentDocuments(other.getArgumentDocuments());
  }
}
