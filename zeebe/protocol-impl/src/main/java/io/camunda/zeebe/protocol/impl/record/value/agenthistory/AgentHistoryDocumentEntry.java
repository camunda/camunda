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
import io.camunda.zeebe.msgpack.property.ObjectProperty;
import io.camunda.zeebe.msgpack.spec.MsgPackHelper;
import io.camunda.zeebe.msgpack.value.ObjectValue;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.document.DocumentReference;
import io.camunda.zeebe.protocol.record.value.AgentHistoryRecordValue.AgentHistoryDocumentEntryValue;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Map;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

@JsonIgnoreProperties({"encodedLength", "empty"})
public final class AgentHistoryDocumentEntry extends ObjectValue
    implements AgentHistoryDocumentEntryValue {

  private static final DirectBuffer NIL_OBJECT = new UnsafeBuffer(MsgPackHelper.NIL);

  private final BinaryProperty handleProp = new BinaryProperty("handle", NIL_OBJECT);
  private final ObjectProperty<DocumentReference> documentReferenceProp =
      new ObjectProperty<>("documentReference", new DocumentReference());

  public AgentHistoryDocumentEntry() {
    super(2);
    declareProperty(handleProp).declareProperty(documentReferenceProp);
  }

  @Override
  public Map<String, Object> getHandle() {
    return MsgPackConverter.convertToMap(handleProp.getValue());
  }

  public AgentHistoryDocumentEntry setHandle(final Map<String, Object> handle) {
    final var data =
        handle == null
            ? NIL_OBJECT
            : BufferUtil.wrapArray(MsgPackConverter.convertToMsgPack(handle));
    handleProp.setValue(data);
    return this;
  }

  @Override
  public DocumentReference getDocumentReference() {
    return documentReferenceProp.getValue();
  }

  public void copy(final AgentHistoryDocumentEntryValue other) {
    setHandle(other.getHandle());
    getDocumentReference().copy(other.getDocumentReference());
  }
}
