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
import com.fasterxml.jackson.databind.deser.std.DelegatingDeserializer;
import com.fasterxml.jackson.databind.jsontype.TypeDeserializer;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.camunda.zeebe.gateway.rest.exception.DeserializationException;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import java.io.IOException;

/**
 * Defaults a missing or null {@code type} field on {@code
 * ProcessInstanceCreationTerminateInstruction} to {@code TERMINATE_PROCESS_INSTANCE} so concrete
 * terminate instruction payloads without {@code type} deserialize cleanly on 8.10.
 */
public class ProcessInstanceCreationTerminateInstructionDeserializer
    extends DelegatingDeserializer {

  private static final String TYPE_FIELD = "type";
  private static final String TERMINATE = RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE.name();

  public ProcessInstanceCreationTerminateInstructionDeserializer(
      final JsonDeserializer<?> delegatee) {
    super(delegatee);
  }

  @Override
  protected JsonDeserializer<?> newDelegatingInstance(final JsonDeserializer<?> newDelegatee) {
    return new ProcessInstanceCreationTerminateInstructionDeserializer(newDelegatee);
  }

  @Override
  public Object deserialize(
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

    if (!TERMINATE.equals(type)) {
      throw new DeserializationException(
          "Unsupported runtime instruction type '%s'. Expected [%s]".formatted(type, TERMINATE));
    }

    try (final var treeParser = node.traverse(codec)) {
      treeParser.nextToken();
      return _delegatee.deserialize(treeParser, deserializationContext);
    }
  }

  /**
   * The generated {@code @JsonTypeInfo} on the parent interface would otherwise reject a missing
   * {@code type} before this deserializer runs.
   */
  @Override
  public Object deserializeWithType(
      final JsonParser jsonParser,
      final DeserializationContext deserializationContext,
      final TypeDeserializer typeDeserializer)
      throws IOException {
    return deserialize(jsonParser, deserializationContext);
  }
}
