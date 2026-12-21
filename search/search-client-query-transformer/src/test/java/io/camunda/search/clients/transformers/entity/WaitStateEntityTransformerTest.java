/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.webapps.schema.entities.waitstate.WaitStateEntity;
import java.time.OffsetDateTime;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class WaitStateEntityTransformerTest {

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = "2026-01-01T12:00:00.123Z")
  void shouldPreserveStartDate(final OffsetDateTime startDate) {
    // given
    final var document =
        new WaitStateEntity()
            .setId("1")
            .setProcessInstanceKey(2L)
            .setElementInstanceKey(3L)
            .setElementId("catchSignal")
            .setElementType("INTERMEDIATE_CATCH_EVENT")
            .setBpmnProcessId("process")
            .setWaitStateType("SIGNAL")
            .setDetails("{\"signalName\":\"signal\"}")
            .setTenantId("<default>")
            .setStartDate(startDate);

    // when
    final var entity = new WaitStateEntityTransformer().apply(document);

    // then
    assertThat(entity.startDate()).isEqualTo(startDate);
  }
}
