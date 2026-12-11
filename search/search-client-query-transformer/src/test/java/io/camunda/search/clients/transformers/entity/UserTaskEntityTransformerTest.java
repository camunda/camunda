/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.webapps.schema.entities.usertask.TaskEntity;
import io.camunda.webapps.schema.entities.usertask.TaskState;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;

class UserTaskEntityTransformerTest {

  private final UserTaskEntityTransformer transformer = new UserTaskEntityTransformer();

  @Test
  void shouldMapDisplayName() {
    // given
    final var stored = storedTask().setDisplayName("Claim 42");

    // when
    final var entity = transformer.apply(stored);

    // then
    assertThat(entity.displayName()).isEqualTo("Claim 42");
    assertThat(entity.name()).isEqualTo("Review");
  }

  @Test
  void shouldMapMissingDisplayNameToNull() {
    // given a task stored before the display name existed
    final var stored = storedTask();

    // when
    final var entity = transformer.apply(stored);

    // then
    assertThat(entity.displayName()).isNull();
  }

  private static TaskEntity storedTask() {
    return new TaskEntity()
        .setKey(1L)
        .setFlowNodeBpmnId("review")
        .setName("Review")
        .setBpmnProcessId("claimProcess")
        .setCreationTime(OffsetDateTime.parse("2026-01-01T00:00:00Z"))
        .setState(TaskState.CREATED)
        .setProcessDefinitionId("2")
        .setProcessInstanceId("3")
        .setFlowNodeInstanceId("4")
        .setTenantId("tenant-a");
  }
}
