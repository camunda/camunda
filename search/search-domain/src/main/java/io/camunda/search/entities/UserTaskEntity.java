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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;

@JsonIgnoreProperties(ignoreUnknown = true)
public record UserTaskEntity(
    Long userTaskKey,
    String elementId,
    @Nullable String name,
    String processDefinitionId,
    @Nullable String processName,
    OffsetDateTime creationDate,
    @Nullable OffsetDateTime completionDate,
    @Nullable String assignee,
    UserTaskState state,
    @Nullable Long formKey,
    Long processDefinitionKey,
    Long processInstanceKey,
    @Nullable Long rootProcessInstanceKey,
    @Nullable String businessId,
    Long elementInstanceKey,
    String tenantId,
    @Nullable OffsetDateTime dueDate,
    @Nullable OffsetDateTime followUpDate,
    List<String> candidateGroups,
    List<String> candidateUsers,
    @Nullable String externalFormReference,
    // absent on user tasks imported by the Tasklist 8.5/8.6 importer-850; UserTaskServices fills
    // it from the process cache.
    @Nullable Integer processDefinitionVersion,
    Map<String, String> customHeaders,
    @Nullable Integer priority,
    Set<String> tags,
    boolean isSuspended,
    @Nullable String displayName,
    // the effective value of the variables requested with UserTaskQuery#includeVariables, set by
    // UserTaskServices. Empty when none were requested or none of the names was found.
    List<VariableEntity> variables)
    implements TenantOwnedEntity {

  public UserTaskEntity(
      final Long userTaskKey,
      final String elementId,
      final @Nullable String name,
      final String processDefinitionId,
      final @Nullable String processName,
      final OffsetDateTime creationDate,
      final @Nullable OffsetDateTime completionDate,
      final @Nullable String assignee,
      final UserTaskState state,
      final @Nullable Long formKey,
      final Long processDefinitionKey,
      final Long processInstanceKey,
      final @Nullable Long rootProcessInstanceKey,
      final @Nullable String businessId,
      final Long elementInstanceKey,
      final String tenantId,
      final @Nullable OffsetDateTime dueDate,
      final @Nullable OffsetDateTime followUpDate,
      final List<String> candidateGroups,
      final List<String> candidateUsers,
      final @Nullable String externalFormReference,
      final @Nullable Integer processDefinitionVersion,
      final Map<String, String> customHeaders,
      final @Nullable Integer priority,
      final Set<String> tags,
      final boolean isSuspended,
      final @Nullable String displayName) {
    this(
        userTaskKey,
        elementId,
        name,
        processDefinitionId,
        processName,
        creationDate,
        completionDate,
        assignee,
        state,
        formKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        businessId,
        elementInstanceKey,
        tenantId,
        dueDate,
        followUpDate,
        candidateGroups,
        candidateUsers,
        externalFormReference,
        processDefinitionVersion,
        customHeaders,
        priority,
        tags,
        isSuspended,
        displayName,
        new ArrayList<>());
  }

  public UserTaskEntity {
    Objects.requireNonNull(userTaskKey, "userTaskKey");
    Objects.requireNonNull(elementId, "elementId");
    Objects.requireNonNull(processDefinitionId, "processDefinitionId");
    Objects.requireNonNull(creationDate, "creationDate");
    Objects.requireNonNull(state, "state");
    Objects.requireNonNull(processDefinitionKey, "processDefinitionKey");
    Objects.requireNonNull(processInstanceKey, "processInstanceKey");
    Objects.requireNonNull(elementInstanceKey, "elementInstanceKey");
    Objects.requireNonNull(tenantId, "tenantId");
    // Mutable collections are required: MyBatis hydrates collection-mapped fields (e.g. from a
    // <collection> result map or a LEFT JOIN) by calling .add() on the existing instance.
    // Immutable defaults (e.g. List.of()) would cause UnsupportedOperationException at runtime.
    candidateGroups = candidateGroups != null ? candidateGroups : new ArrayList<>();
    candidateUsers = candidateUsers != null ? candidateUsers : new ArrayList<>();
    customHeaders = customHeaders != null ? customHeaders : new HashMap<>();
    tags = tags != null ? tags : new HashSet<>();
    variables = variables != null ? variables : new ArrayList<>();
  }

  public UserTaskEntity withName(final String newName) {
    return new UserTaskEntity(
        userTaskKey,
        elementId,
        newName,
        processDefinitionId,
        processName,
        creationDate,
        completionDate,
        assignee,
        state,
        formKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        businessId,
        elementInstanceKey,
        tenantId,
        dueDate,
        followUpDate,
        candidateGroups,
        candidateUsers,
        externalFormReference,
        processDefinitionVersion,
        customHeaders,
        priority,
        tags,
        isSuspended,
        displayName,
        variables);
  }

  public UserTaskEntity withProcessName(final String newProcessName) {
    return new UserTaskEntity(
        userTaskKey,
        elementId,
        name,
        processDefinitionId,
        newProcessName,
        creationDate,
        completionDate,
        assignee,
        state,
        formKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        businessId,
        elementInstanceKey,
        tenantId,
        dueDate,
        followUpDate,
        candidateGroups,
        candidateUsers,
        externalFormReference,
        processDefinitionVersion,
        customHeaders,
        priority,
        tags,
        isSuspended,
        displayName,
        variables);
  }

  public UserTaskEntity withProcessDefinitionVersion(
      final @Nullable Integer newProcessDefinitionVersion) {
    return new UserTaskEntity(
        userTaskKey,
        elementId,
        name,
        processDefinitionId,
        processName,
        creationDate,
        completionDate,
        assignee,
        state,
        formKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        businessId,
        elementInstanceKey,
        tenantId,
        dueDate,
        followUpDate,
        candidateGroups,
        candidateUsers,
        externalFormReference,
        newProcessDefinitionVersion,
        customHeaders,
        priority,
        tags,
        isSuspended,
        displayName,
        variables);
  }

  public UserTaskEntity withVariables(final List<VariableEntity> newVariables) {
    return new UserTaskEntity(
        userTaskKey,
        elementId,
        name,
        processDefinitionId,
        processName,
        creationDate,
        completionDate,
        assignee,
        state,
        formKey,
        processDefinitionKey,
        processInstanceKey,
        rootProcessInstanceKey,
        businessId,
        elementInstanceKey,
        tenantId,
        dueDate,
        followUpDate,
        candidateGroups,
        candidateUsers,
        externalFormReference,
        processDefinitionVersion,
        customHeaders,
        priority,
        tags,
        isSuspended,
        displayName,
        newVariables);
  }

  public boolean hasName() {
    return name != null && !name.isBlank();
  }

  public boolean hasProcessName() {
    return !StringUtils.isBlank(processName);
  }

  public enum UserTaskState {
    CREATING,
    CREATED,
    ASSIGNING,
    UPDATING,
    COMPLETING,
    COMPLETED,
    CANCELING,
    CANCELED,
    FAILED
  }
}
