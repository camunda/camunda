/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.entity;

import io.camunda.search.clients.transformers.ServiceTransformer;
import io.camunda.search.entities.CommentEntity;
import io.camunda.search.entities.CommentEntity.CommentCreatorType;

public class CommentEntityTransformer
    implements ServiceTransformer<
        io.camunda.webapps.schema.entities.comment.CommentEntity, CommentEntity> {

  @Override
  public CommentEntity apply(
      final io.camunda.webapps.schema.entities.comment.CommentEntity source) {
    return new CommentEntity(
        source.getKey(),
        source.getProcessInstanceKey(),
        source.getProcessDefinitionKey(),
        source.getBpmnProcessId(),
        source.getTenantId(),
        source.getContent(),
        source.getCreatorId(),
        source.getCreatorType() == null
            ? null
            : CommentCreatorType.valueOf(source.getCreatorType()),
        source.getCreationDate());
  }
}
