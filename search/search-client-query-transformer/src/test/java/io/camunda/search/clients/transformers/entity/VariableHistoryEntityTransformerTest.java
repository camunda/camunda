/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.webapps.schema.entities.variablehistory.VariableHistoryActorType;
import io.camunda.webapps.schema.entities.variablehistory.VariableHistoryEntity;
import io.camunda.webapps.schema.entities.variablehistory.VariableHistoryOperationType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import java.time.OffsetDateTime;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class VariableHistoryEntityTransformerTest {

  private final VariableHistoryEntityTransformer transformer =
      new VariableHistoryEntityTransformer();

  @ParameterizedTest
  @EnumSource(VariableHistoryOperationType.class)
  void shouldMapEveryStoredOperationType(final VariableHistoryOperationType storedType) {
    // given
    final var entity = storedEntity().setOperationType(storedType);

    // when
    final var item = transformer.apply(entity);

    // then
    assertThat(item.operationType())
        .describedAs(
            "The search domain enum must have a value for the stored operation type %s", storedType)
        .isEqualTo(VariableHistoryItemOperationType.valueOf(storedType.name()));
  }

  @ParameterizedTest
  @EnumSource(VariableHistoryActorType.class)
  void shouldMapEveryStoredActorType(final VariableHistoryActorType storedType) {
    // given
    final var entity = storedEntity().setActorType(storedType);

    // when
    final var item = transformer.apply(entity);

    // then
    assertThat(item.actorType())
        .describedAs(
            "The search domain enum must have a value for the stored actor type %s", storedType)
        .isEqualTo(VariableHistoryItemActorType.valueOf(storedType.name()));
  }

  private static VariableHistoryEntity storedEntity() {
    return new VariableHistoryEntity()
        .setVariableHistoryItemKey(1L)
        .setVariableKey(2L)
        .setName("name")
        .setValue("value")
        .setIsPreview(false)
        .setScopeKey(3L)
        .setProcessInstanceKey(4L)
        .setProcessDefinitionKey(5L)
        .setProcessDefinitionId("process")
        .setTenantId("tenant")
        .setTimestamp(OffsetDateTime.now())
        .setOperationType(VariableHistoryOperationType.CREATE)
        .setVariableOperationType(VariableOperationType.API)
        .setActorType(VariableHistoryActorType.USER);
  }
}
