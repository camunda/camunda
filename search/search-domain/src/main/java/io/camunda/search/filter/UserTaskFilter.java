/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.filter;

import static io.camunda.util.CollectionUtil.addValuesToList;
import static io.camunda.util.CollectionUtil.collectValues;
import static io.camunda.util.CollectionUtil.collectValuesAsList;

import io.camunda.util.FilterUtil;
import io.camunda.util.ObjectBuilder;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public record UserTaskFilter(
    List<Long> userTaskKeys,
    List<String> elementIds,
    List<Operation<String>> nameOperations,
    List<Operation<String>> displayNameOperations,
    List<Operation<String>> processDefinitionIdOperations,
    List<Operation<String>> assigneeOperations,
    List<Operation<String>> businessIdOperations,
    List<Operation<Integer>> priorityOperations,
    List<Operation<String>> stateOperations,
    List<Operation<Long>> processInstanceKeyOperations,
    List<Operation<Long>> rootProcessInstanceKeyOperations,
    List<Operation<Long>> processDefinitionKeyOperations,
    List<Operation<String>> candidateUserOperations,
    List<Operation<String>> candidateGroupOperations,
    List<Operation<String>> tenantIdOperations,
    List<VariableValueFilter> processInstanceVariableFilter,
    List<VariableValueFilter> localVariableFilters,
    List<Long> elementInstanceKeys,
    List<Operation<OffsetDateTime>> creationDateOperations,
    List<Operation<OffsetDateTime>> completionDateOperations,
    List<Operation<OffsetDateTime>> followUpDateOperations,
    List<Operation<OffsetDateTime>> dueDateOperations,
    Set<String> tags,
    String type,
    Boolean isSuspended,
    List<UserTaskFilter> orFilters)
    implements FilterBase {

  public static final class Builder implements ObjectBuilder<UserTaskFilter> {

    private List<Long> userTaskKeys;
    private List<String> elementIds;
    private List<Operation<String>> nameOperations;
    private List<Operation<String>> displayNameOperations;
    private List<Operation<String>> processDefinitionIdOperations;
    private List<Operation<String>> assigneeOperations;
    private List<Operation<String>> businessIdOperations;
    private List<Operation<Integer>> priorityOperations;
    private List<Operation<String>> stateOperations;
    private List<Operation<Long>> processInstanceKeyOperations;
    private List<Operation<Long>> rootProcessInstanceKeyOperations;
    private List<Operation<Long>> processDefinitionKeyOperations;
    private List<Operation<String>> candidateUserOperations;
    private List<Operation<String>> candidateGroupOperations;
    private List<Operation<String>> tenantIdOperations;
    private List<VariableValueFilter> processInstanceVariableFilters;
    private List<VariableValueFilter> localVariableFilters;
    private List<Long> elementInstanceKeys;
    private List<Operation<OffsetDateTime>> creationDateOperations;
    private List<Operation<OffsetDateTime>> completionDateOperations;
    private List<Operation<OffsetDateTime>> followUpDateOperations;
    private List<Operation<OffsetDateTime>> dueDateOperations;
    private Set<String> tags;
    private String type;
    private Boolean isSuspended;
    private List<UserTaskFilter> orFilters;

    public Builder userTaskKeys(final Long... values) {
      return userTaskKeys(collectValuesAsList(values));
    }

    public Builder userTaskKeys(final List<Long> values) {
      userTaskKeys = addValuesToList(userTaskKeys, values);
      return this;
    }

    public Builder elementIds(final String... values) {
      return elementIds(collectValuesAsList(values));
    }

    public Builder elementIds(final List<String> values) {
      elementIds = addValuesToList(elementIds, values);
      return this;
    }

    public Builder nameOperations(final List<Operation<String>> operations) {
      nameOperations = addValuesToList(nameOperations, operations);
      return this;
    }

    public Builder names(final String value, final String... values) {
      return nameOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    @SafeVarargs
    public final Builder nameOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return nameOperations(collectValues(operation, operations));
    }

    public Builder displayNameOperations(final List<Operation<String>> operations) {
      displayNameOperations = addValuesToList(displayNameOperations, operations);
      return this;
    }

    public Builder displayNames(final String value, final String... values) {
      return displayNameOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    @SafeVarargs
    public final Builder displayNameOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return displayNameOperations(collectValues(operation, operations));
    }

    public Builder processDefinitionIdOperations(final List<Operation<String>> operations) {
      processDefinitionIdOperations = addValuesToList(processDefinitionIdOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder processDefinitionIdOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return processDefinitionIdOperations(collectValues(operation, operations));
    }

    public Builder processDefinitionIds(final String value, final String... values) {
      return processDefinitionIdOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    public Builder assigneeOperations(final List<Operation<String>> operations) {
      assigneeOperations = addValuesToList(assigneeOperations, operations);
      return this;
    }

    public Builder assignees(final String value, final String... values) {
      return assigneeOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    @SafeVarargs
    public final Builder assigneeOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return assigneeOperations(collectValues(operation, operations));
    }

    public Builder businessIdOperations(final List<Operation<String>> operations) {
      businessIdOperations = addValuesToList(businessIdOperations, operations);
      return this;
    }

    public Builder businessIds(final String value, final String... values) {
      return businessIdOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    @SafeVarargs
    public final Builder businessIdOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return businessIdOperations(collectValues(operation, operations));
    }

    public Builder priorityOperations(final List<Operation<Integer>> operations) {
      priorityOperations = addValuesToList(priorityOperations, operations);
      return this;
    }

    public Builder priorities(final Integer value, final Integer... values) {
      return priorityOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    @SafeVarargs
    public final Builder priorityOperations(
        final Operation<Integer> operation, final Operation<Integer>... operations) {
      return priorityOperations(collectValues(operation, operations));
    }

    public Builder stateOperations(final List<Operation<String>> operations) {
      stateOperations = addValuesToList(stateOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder stateOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return stateOperations(collectValues(operation, operations));
    }

    public Builder states(final String value, final String... values) {
      return states(collectValues(value, values));
    }

    public Builder states(final List<String> values) {
      return stateOperations(FilterUtil.mapDefaultToOperation(values));
    }

    public Builder processInstanceKeyOperations(final List<Operation<Long>> operations) {
      processInstanceKeyOperations = addValuesToList(processInstanceKeyOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder processInstanceKeyOperations(
        final Operation<Long> operation, final Operation<Long>... operations) {
      return processInstanceKeyOperations(collectValues(operation, operations));
    }

    public Builder processInstanceKeys(final Long value, final Long... values) {
      return processInstanceKeyOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    public Builder rootProcessInstanceKeyOperations(final List<Operation<Long>> operations) {
      rootProcessInstanceKeyOperations =
          addValuesToList(rootProcessInstanceKeyOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder rootProcessInstanceKeyOperations(
        final Operation<Long> operation, final Operation<Long>... operations) {
      return rootProcessInstanceKeyOperations(collectValues(operation, operations));
    }

    public Builder rootProcessInstanceKeys(final Long value, final Long... values) {
      return rootProcessInstanceKeyOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    public Builder processDefinitionKeyOperations(final List<Operation<Long>> operations) {
      processDefinitionKeyOperations = addValuesToList(processDefinitionKeyOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder processDefinitionKeyOperations(
        final Operation<Long> operation, final Operation<Long>... operations) {
      return processDefinitionKeyOperations(collectValues(operation, operations));
    }

    public Builder processDefinitionKeys(final Long value, final Long... values) {
      return processDefinitionKeyOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    public Builder candidateUserOperations(final List<Operation<String>> operations) {
      candidateUserOperations = addValuesToList(candidateUserOperations, operations);
      return this;
    }

    public Builder candidateUsers(final String value, final String... values) {
      return candidateUserOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    @SafeVarargs
    public final Builder candidateUserOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return candidateUserOperations(collectValues(operation, operations));
    }

    public Builder candidateGroupOperations(final List<Operation<String>> operations) {
      candidateGroupOperations = addValuesToList(candidateGroupOperations, operations);
      return this;
    }

    public Builder candidateGroups(final String value, final String... values) {
      return candidateGroupOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    @SafeVarargs
    public final Builder candidateGroupOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return candidateGroupOperations(collectValues(operation, operations));
    }

    public Builder tenantIds(final String value, final String... values) {
      return tenantIdOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    @SafeVarargs
    public final Builder tenantIdOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return tenantIdOperations(collectValues(operation, operations));
    }

    public Builder tenantIdOperations(final List<Operation<String>> operations) {
      tenantIdOperations = addValuesToList(tenantIdOperations, operations);
      return this;
    }

    public Builder processInstanceVariables(final List<VariableValueFilter> values) {
      processInstanceVariableFilters = addValuesToList(processInstanceVariableFilters, values);
      return this;
    }

    public Builder localVariables(final List<VariableValueFilter> values) {
      localVariableFilters = addValuesToList(localVariableFilters, values);
      return this;
    }

    public Builder elementInstanceKeys(final Long... values) {
      return elementInstanceKeys(collectValuesAsList(values));
    }

    public Builder elementInstanceKeys(final List<Long> values) {
      elementInstanceKeys = addValuesToList(elementInstanceKeys, values);
      return this;
    }

    public Builder creationDateOperations(final List<Operation<OffsetDateTime>> operations) {
      creationDateOperations = addValuesToList(creationDateOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder creationDateOperations(
        final Operation<OffsetDateTime> operation, final Operation<OffsetDateTime>... operations) {
      return creationDateOperations(collectValues(operation, operations));
    }

    public Builder completionDateOperations(final List<Operation<OffsetDateTime>> operations) {
      completionDateOperations = addValuesToList(completionDateOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder completionDateOperations(
        final Operation<OffsetDateTime> operation, final Operation<OffsetDateTime>... operations) {
      return completionDateOperations(collectValues(operation, operations));
    }

    public Builder followUpDateOperations(final List<Operation<OffsetDateTime>> operations) {
      followUpDateOperations = addValuesToList(followUpDateOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder followUpDateOperations(
        final Operation<OffsetDateTime> operation, final Operation<OffsetDateTime>... operations) {
      return followUpDateOperations(collectValues(operation, operations));
    }

    public Builder dueDateOperations(final List<Operation<OffsetDateTime>> operations) {
      dueDateOperations = addValuesToList(dueDateOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder dueDateOperations(
        final Operation<OffsetDateTime> operation, final Operation<OffsetDateTime>... operations) {
      return dueDateOperations(collectValues(operation, operations));
    }

    public Builder tags(final Set<String> value) {
      tags = value;
      return this;
    }

    public Builder type(final String value) {
      type = value;
      return this;
    }

    public Builder isSuspended(final Boolean value) {
      isSuspended = value;
      return this;
    }

    public Builder addOrOperation(final UserTaskFilter orOperation) {
      if (orFilters == null) {
        orFilters = new ArrayList<>();
      }
      orFilters.add(orOperation);
      return this;
    }

    public Builder orFilters(final List<UserTaskFilter> orFilters) {
      this.orFilters = orFilters;
      return this;
    }

    @Override
    public UserTaskFilter build() {
      return new UserTaskFilter(
          Objects.requireNonNullElse(userTaskKeys, Collections.emptyList()),
          Objects.requireNonNullElse(elementIds, Collections.emptyList()),
          Objects.requireNonNullElse(nameOperations, Collections.emptyList()),
          Objects.requireNonNullElse(displayNameOperations, Collections.emptyList()),
          Objects.requireNonNullElse(processDefinitionIdOperations, Collections.emptyList()),
          Objects.requireNonNullElse(assigneeOperations, Collections.emptyList()),
          Objects.requireNonNullElse(businessIdOperations, Collections.emptyList()),
          Objects.requireNonNullElse(priorityOperations, Collections.emptyList()),
          Objects.requireNonNullElse(stateOperations, Collections.emptyList()),
          Objects.requireNonNullElse(processInstanceKeyOperations, Collections.emptyList()),
          Objects.requireNonNullElse(rootProcessInstanceKeyOperations, Collections.emptyList()),
          Objects.requireNonNullElse(processDefinitionKeyOperations, Collections.emptyList()),
          Objects.requireNonNullElse(candidateUserOperations, Collections.emptyList()),
          Objects.requireNonNullElse(candidateGroupOperations, Collections.emptyList()),
          Objects.requireNonNullElse(tenantIdOperations, Collections.emptyList()),
          Objects.requireNonNullElse(processInstanceVariableFilters, Collections.emptyList()),
          Objects.requireNonNullElse(localVariableFilters, Collections.emptyList()),
          Objects.requireNonNullElse(elementInstanceKeys, Collections.emptyList()),
          Objects.requireNonNullElse(creationDateOperations, Collections.emptyList()),
          Objects.requireNonNullElse(completionDateOperations, Collections.emptyList()),
          Objects.requireNonNullElse(followUpDateOperations, Collections.emptyList()),
          Objects.requireNonNullElse(dueDateOperations, Collections.emptyList()),
          tags,
          type,
          isSuspended,
          orFilters);
    }
  }
}
