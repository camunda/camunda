/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.jackson;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.value.VariableDocumentRecordValue;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;

final class DeserializedVariableDocumentHashTest {
  private final ObjectMapper mapper = new ObjectMapper().registerModule(new ZeebeProtocolModule());

  @Test
  void shouldComputeEqualityAndHashCodeFromCurrentNestedVariables() throws IOException {
    // given
    final VariableDocumentRecordValue original = readPayload("[\"users\",\"admins\"]");
    final VariableDocumentRecordValue fresh = readPayload("[\"users\"]");
    final List<?> groups = (List<?>) original.getVariables().get("groups");
    // hash both values, as a hash-based collection would, before the nested variable changes
    original.hashCode();
    fresh.hashCode();

    // when
    groups.remove("admins");

    // then
    assertThat(original.getVariables()).isEqualTo(fresh.getVariables());
    assertThat(original.hashCode()).isEqualTo(fresh.hashCode());
    assertThat(original).isEqualTo(fresh);
  }

  private VariableDocumentRecordValue readPayload(final String groups) throws IOException {
    final String json =
        "{\"valueType\":\"VARIABLE_DOCUMENT\",\"intent\":\"UPDATED\",\"value\":{\"variables\":{\"groups\":"
            + groups
            + "}}}";
    return (VariableDocumentRecordValue) mapper.readValue(json, Record.class).getValue();
  }
}
