/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.entities;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.security.core.authz.TenantOwnedEntity;
import java.time.OffsetDateTime;
import org.jspecify.annotations.Nullable;

/** A comment on a process instance. */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CommentEntity(
    Long commentKey,
    Long processInstanceKey,
    Long processDefinitionKey,
    String processDefinitionId,
    String tenantId,
    String content,
    @Nullable String creatorId,
    @Nullable CommentCreatorType creatorType,
    OffsetDateTime creationDate)
    implements TenantOwnedEntity {

  /** Who created the comment: a user, or a client such as a job worker. */
  public enum CommentCreatorType {
    USER,
    CLIENT
  }
}
