/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.deserializer;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.jsontype.TypeDeserializer;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.camunda.gateway.protocol.model.ProcessInstanceCreationRuntimeInstruction;
import io.camunda.gateway.protocol.model.ProcessInstanceCreationStubCallActivitiesInstruction;
import io.camunda.gateway.protocol.model.ProcessInstanceCreationTerminateInstruction;
import io.camunda.zeebe.gateway.rest.exception.DeserializationException;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import java.io.IOException;

/**
 * Selects the runtime instruction by its {@code type} value. A missing {@code type} means {@code
 * TERMINATE_PROCESS_INSTANCE}, because {@code type} is optional on the terminate instruction since
 * 8.9.
 */
public class ProcessInstanceCreationRuntimeInstructionDeserializer
    extends JsonDeserializer<ProcessInstanceCreationRuntimeInstruction> {

  private static final String TYPE_FIELD = "type";
  private static final String TERMINATE = RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE.name();
  private static final String STUB_CALL_ACTIVITIES =
      RuntimeInstructionType.STUB_CALL_ACTIVITIES.name();

  @Override
  public ProcessInstanceCreationRuntimeInstruction deserialize(
      final JsonParser jsonParser, final DeserializationContext deserializationContext)
      throws IOException {
    final var codec = jsonParser.getCodec();
    if (!(codec.readTree(jsonParser) instanceof final ObjectNode node)) {
      throw new DeserializationException("Expected the runtime instruction to be an object");
    }

    final var typeNode = node.get(TYPE_FIELD);
    final String type;
    if (typeNode == null || typeNode.isNull()) {
      type = TERMINATE;
      node.put(TYPE_FIELD, type);
    } else {
      type = typeNode.asText();
    }

    if (TERMINATE.equals(type)) {
      return codec.treeToValue(node, ProcessInstanceCreationTerminateInstruction.class);
    }
    if (STUB_CALL_ACTIVITIES.equals(type)) {
      return codec.treeToValue(node, ProcessInstanceCreationStubCallActivitiesInstruction.class);
    }
    throw new DeserializationException(
        "Unsupported runtime instruction type '%s'. Expected one of [%s, %s]"
            .formatted(type, TERMINATE, STUB_CALL_ACTIVITIES));
  }

  /** The generated {@code @JsonTypeInfo} on the union would otherwise bypass this deserializer. */
  @Override
  public Object deserializeWithType(
      final JsonParser jsonParser,
      final DeserializationContext deserializationContext,
      final TypeDeserializer typeDeserializer)
      throws IOException {
    return deserialize(jsonParser, deserializationContext);
  }
}
