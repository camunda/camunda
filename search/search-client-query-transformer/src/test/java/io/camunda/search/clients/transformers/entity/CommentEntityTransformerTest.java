/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.entity;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.entities.CommentEntity.CommentCreatorType;
import io.camunda.webapps.schema.entities.comment.CommentEntity;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;

class CommentEntityTransformerTest {

  private final CommentEntityTransformer transformer = new CommentEntityTransformer();

  @Test
  void shouldMapAllFields() {
    // given
    final var creationDate = OffsetDateTime.parse("2024-01-01T00:00:00Z");
    final var source =
        new CommentEntity()
            .setId("100")
            .setKey(100L)
            .setPartitionId(1)
            .setProcessInstanceKey(200L)
            .setProcessDefinitionKey(300L)
            .setBpmnProcessId("myProcess")
            .setTenantId("<default>")
            .setContent("Customer called back")
            .setCreatorId("demo")
            .setCreatorType("CLIENT")
            .setCreationDate(creationDate);

    // when
    final var result = transformer.apply(source);

    // then
    assertThat(result.commentKey()).isEqualTo(100L);
    assertThat(result.processInstanceKey()).isEqualTo(200L);
    assertThat(result.processDefinitionKey()).isEqualTo(300L);
    assertThat(result.processDefinitionId()).isEqualTo("myProcess");
    assertThat(result.tenantId()).isEqualTo("<default>");
    assertThat(result.content()).isEqualTo("Customer called back");
    assertThat(result.creatorId()).isEqualTo("demo");
    assertThat(result.creatorType()).isEqualTo(CommentCreatorType.CLIENT);
    assertThat(result.creationDate()).isEqualTo(creationDate);
  }

  @Test
  void shouldMapUnknownCreatorToNull() {
    // given
    final var source = new CommentEntity().setId("100").setKey(100L);

    // when
    final var result = transformer.apply(source);

    // then
    assertThat(result.creatorId()).isNull();
    assertThat(result.creatorType()).isNull();
  }
}
