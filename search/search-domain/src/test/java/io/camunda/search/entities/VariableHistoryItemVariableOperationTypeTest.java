/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.entities;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

public class VariableHistoryItemVariableOperationTypeTest {

  /**
   * The engine writes these two types, but the variable history stores the regular types for them,
   * so the search enum and the public API enum do not need them.
   */
  @ParameterizedTest
  @EnumSource(
      value = VariableOperationType.class,
      mode = EnumSource.Mode.EXCLUDE,
      names = {"USER_TASK_COMPLETION_LOCAL", "USER_TASK_COMPLETION_OUTPUT_MAPPING"})
  void shouldContainProtocolVariableOperationType(final VariableOperationType protocolType) {
    // given
    final List<String> names =
        Arrays.stream(VariableHistoryItemVariableOperationType.values()).map(Enum::name).toList();

    // then
    assertThat(names)
        .describedAs(
            """
            The enum VariableHistoryItemVariableOperationType should contain a value for: %s. \
            The protocol has a new variable operation type; add it here and to the public API enum.""",
            protocolType)
        .contains(protocolType.name());
  }
}
