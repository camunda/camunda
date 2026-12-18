/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.agenthistory;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.zeebe.msgpack.property.BinaryProperty;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.ObjectProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.msgpack.spec.MsgPackHelper;
import io.camunda.zeebe.msgpack.value.ObjectValue;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.document.DocumentReference;
import io.camunda.zeebe.protocol.record.value.AgentHistoryContentType;
import io.camunda.zeebe.protocol.record.value.AgentHistoryRecordValue.AgentHistoryMessageContentValue;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Map;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

@JsonIgnoreProperties({"encodedLength", "empty"})
public final class AgentHistoryMessageContent extends ObjectValue
    implements AgentHistoryMessageContentValue {

  private static final DirectBuffer NIL_OBJECT = new UnsafeBuffer(MsgPackHelper.NIL);

  private final EnumProperty<AgentHistoryContentType> contentTypeProp =
      new EnumProperty<>(
          "contentType", AgentHistoryContentType.class, AgentHistoryContentType.UNSPECIFIED);
  private final StringProperty textProp = new StringProperty("text", "");
  private final ObjectProperty<DocumentReference> documentReferenceProp =
      new ObjectProperty<>("documentReference", new DocumentReference());
  private final BinaryProperty objectProp = new BinaryProperty("object", NIL_OBJECT);
  private final BinaryProperty handleProp = new BinaryProperty("handle", NIL_OBJECT);
  private final StringProperty deliveryProp = new StringProperty("delivery", "");

  public AgentHistoryMessageContent() {
    super(6);
    declareProperty(contentTypeProp)
        .declareProperty(textProp)
        .declareProperty(documentReferenceProp)
        .declareProperty(objectProp)
        .declareProperty(handleProp)
        .declareProperty(deliveryProp);
  }

  @Override
  public AgentHistoryContentType getContentType() {
    return contentTypeProp.getValue();
  }

  public AgentHistoryMessageContent setContentType(final AgentHistoryContentType contentType) {
    contentTypeProp.setValue(contentType);
    return this;
  }

  @Override
  public String getText() {
    return BufferUtil.bufferAsString(textProp.getValue());
  }

  public AgentHistoryMessageContent setText(final String text) {
    textProp.setValue(text);
    return this;
  }

  @Override
  public DocumentReference getDocumentReference() {
    return documentReferenceProp.getValue();
  }

  @Override
  public Object getObject() {
    return MsgPackConverter.convertToObject(objectProp.getValue(), Object.class);
  }

  public AgentHistoryMessageContent setObject(final Object object) {
    final var data =
        object == null
            ? NIL_OBJECT
            : BufferUtil.wrapArray(MsgPackConverter.convertToMsgPack(object));
    objectProp.setValue(data);
    return this;
  }

  @Override
  public Map<String, Object> getHandle() {
    return MsgPackConverter.convertToMap(handleProp.getValue());
  }

  public AgentHistoryMessageContent setHandle(final Map<String, Object> handle) {
    final var data =
        handle == null
            ? NIL_OBJECT
            : BufferUtil.wrapArray(MsgPackConverter.convertToMsgPack(handle));
    handleProp.setValue(data);
    return this;
  }

  @Override
  public String getDelivery() {
    return BufferUtil.bufferAsString(deliveryProp.getValue());
  }

  public AgentHistoryMessageContent setDelivery(final String delivery) {
    deliveryProp.setValue(delivery);
    return this;
  }

  public void copy(final AgentHistoryMessageContentValue other) {
    setContentType(other.getContentType());
    setText(other.getText());
    getDocumentReference().copy(other.getDocumentReference());
    setObject(other.getObject());
    setHandle(other.getHandle());
    setDelivery(other.getDelivery());
  }
}
