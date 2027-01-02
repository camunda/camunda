/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http.search;

import static io.camunda.gateway.mapping.http.validator.ErrorMessages.ERROR_MESSAGE_AT_LEAST_ONE_FIELD;
import static io.camunda.gateway.mapping.http.validator.ErrorMessages.ERROR_MESSAGE_ONLY_ONE_FIELD;
import static java.util.Optional.ofNullable;
import static java.util.function.Predicate.not;

import io.camunda.gateway.protocol.model.AdvancedDateTimeFilter;
import io.camunda.gateway.protocol.model.AdvancedElementInstanceStateFilter;
import io.camunda.gateway.protocol.model.AdvancedIncidentErrorTypeFilter;
import io.camunda.gateway.protocol.model.AdvancedIncidentStateFilter;
import io.camunda.gateway.protocol.model.AdvancedIntegerFilter;
import io.camunda.gateway.protocol.model.AdvancedProcessInstanceStateFilter;
import io.camunda.gateway.protocol.model.AdvancedStringFilter;
import io.camunda.gateway.protocol.model.AdvancedWaitStateElementTypeFilter;
import io.camunda.gateway.protocol.model.AdvancedWaitStateTypeFilter;
import io.camunda.gateway.protocol.model.BasicStringFilter;
import io.camunda.gateway.protocol.model.BasicStringFilterProperty;
import io.camunda.gateway.protocol.model.CursorBackwardPagination;
import io.camunda.gateway.protocol.model.CursorForwardPagination;
import io.camunda.gateway.protocol.model.ElementInstanceFilter;
import io.camunda.gateway.protocol.model.ElementInstanceFilterFields;
import io.camunda.gateway.protocol.model.ElementInstanceWaitStateFilter;
import io.camunda.gateway.protocol.model.LimitPagination;
import io.camunda.gateway.protocol.model.OffsetPagination;
import io.camunda.gateway.protocol.model.ProcessDefinitionFilterFields;
import io.camunda.gateway.protocol.model.ProcessInstanceFilterFields;
import io.camunda.gateway.protocol.model.StringFilterProperty;
import io.camunda.gateway.protocol.model.UserTaskFilterFields;
import io.camunda.gateway.protocol.model.VariableValueFilterProperty;
import io.camunda.gateway.protocol.model.simple.IncidentFilter;
import io.camunda.gateway.protocol.model.simple.SearchQueryPageRequest;
import io.camunda.gateway.protocol.model.simple.SimpleDateTimeFilterProperty;
import io.camunda.service.exception.ServiceError;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;

/**
 * Mapper for converting simple search request models into advanced search query representations.
 *
 * <p>This class provides static helper methods to:
 *
 * <ul>
 *   <li>Validate and map simple {@link SearchQueryPageRequest} instances to advanced pagination
 *       requests (e.g. limit, cursor, and offset-based pagination).
 *   <li>Map simple filters to advanced query components with equality semantics.
 */
public class SimpleSearchQueryMapper {

  public static io.camunda.gateway.protocol.model.SearchQueryPageRequest toPageRequest(
      final @Nullable SearchQueryPageRequest page) {
    if (page == null) {
      return LimitPagination.Builder.create().build();
    }
    // validate fields
    if (isEmpty(page.getLimit())
        && isEmpty(page.getBefore())
        && isEmpty(page.getAfter())
        && isEmpty(page.getFrom())) {
      throw new ServiceException(
          new ServiceError(
              ERROR_MESSAGE_AT_LEAST_ONE_FIELD.formatted(
                      List.of("after", "before", "from", "limit"))
                  + " in the page.",
              Status.INVALID_ARGUMENT));
    }
    if (Stream.of(page.getFrom(), page.getBefore(), page.getAfter())
            .filter(not(SimpleSearchQueryMapper::isEmpty))
            .count()
        > 1) {
      throw new ServiceException(
          new ServiceError(
              ERROR_MESSAGE_ONLY_ONE_FIELD.formatted(List.of("after", "before", "from"))
                  + " in the page.",
              Status.INVALID_ARGUMENT));
    }
    // create page request
    final var before = page.getBefore();
    if (!isEmpty(before)) {
      return CursorBackwardPagination.Builder.create()
          .before(before)
          .limit(page.getLimit())
          .build();
    }
    final var after = page.getAfter();
    if (!isEmpty(after)) {
      return CursorForwardPagination.Builder.create().after(after).limit(page.getLimit()).build();
    }
    final var from = page.getFrom();
    if (!isEmpty(from)) {
      return OffsetPagination.Builder.create().from(from).limit(page.getLimit()).build();
    }
    return LimitPagination.Builder.create().limit(page.getLimit()).build();
  }

  private static boolean isEmpty(final @Nullable Object value) {
    if (value == null) {
      return true;
    }
    if (value instanceof final String str) {
      return str.isBlank();
    }
    return false;
  }

  public static ElementInstanceFilter toElementInstanceFilter(
      final io.camunda.gateway.protocol.model.simple.@Nullable ElementInstanceFilter filter) {
    final var filterModel = ElementInstanceFilter.Builder.create().build();
    if (filter != null) {
      mapElementInstanceFilterFields(toElementInstanceFilterFields(filter), filterModel);
      if (filter.get$Or() != null) {
        for (final var fields : filter.get$Or()) {
          final var mapped = ElementInstanceFilterFields.Builder.create().build();
          mapElementInstanceFilterFields(fields, mapped);
          filterModel.add$OrItem(mapped);
        }
      }
    }
    return filterModel;
  }

  private static io.camunda.gateway.protocol.model.simple.ElementInstanceFilterFields
      toElementInstanceFilterFields(
          final io.camunda.gateway.protocol.model.simple.ElementInstanceFilter source) {
    final var fields = new io.camunda.gateway.protocol.model.simple.ElementInstanceFilterFields();
    ofNullable(source.getType())
        .map(
            type ->
                io.camunda.gateway.protocol.model.simple.ElementInstanceFilterFields.TypeEnum
                    .fromValue(type.getValue()))
        .ifPresent(fields::type);
    return fields
        .processDefinitionId(source.getProcessDefinitionId())
        .state(source.getState())
        .elementId(source.getElementId())
        .elementName(source.getElementName())
        .hasIncident(source.getHasIncident())
        .tenantId(source.getTenantId())
        .elementInstanceKey(source.getElementInstanceKey())
        .processInstanceKey(source.getProcessInstanceKey())
        .processDefinitionKey(source.getProcessDefinitionKey())
        .incidentKey(source.getIncidentKey())
        .startDate(source.getStartDate())
        .endDate(source.getEndDate())
        .elementInstanceScopeKey(source.getElementInstanceScopeKey());
  }

  private static void mapElementInstanceFilterFields(
      final io.camunda.gateway.protocol.model.simple.ElementInstanceFilterFields source,
      final ElementInstanceFilterFields target) {
    ofNullable(source.getProcessDefinitionId()).ifPresent(target::processDefinitionId);
    ofNullable(source.getState())
        .map(state -> AdvancedElementInstanceStateFilter.Builder.create().$eq(state).build())
        .ifPresent(target::state);
    ofNullable(source.getType())
        .map(type -> ElementInstanceFilterFields.TypeEnum.fromValue(type.getValue()))
        .ifPresent(target::type);
    ofNullable(source.getElementId())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::elementId);
    ofNullable(source.getElementName())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::elementName);
    ofNullable(source.getHasIncident()).ifPresent(target::hasIncident);
    ofNullable(source.getTenantId()).ifPresent(target::tenantId);
    ofNullable(source.getElementInstanceKey()).ifPresent(target::elementInstanceKey);
    ofNullable(source.getProcessInstanceKey()).ifPresent(target::processInstanceKey);
    ofNullable(source.getProcessDefinitionKey()).ifPresent(target::processDefinitionKey);
    ofNullable(source.getIncidentKey()).ifPresent(target::incidentKey);
    ofNullable(source.getStartDate())
        .map(SimpleSearchQueryMapper::getDateTimeFilter)
        .ifPresent(target::startDate);
    ofNullable(source.getEndDate())
        .map(SimpleSearchQueryMapper::getDateTimeFilter)
        .ifPresent(target::endDate);
    ofNullable(source.getElementInstanceScopeKey()).ifPresent(target::elementInstanceScopeKey);
  }

  public static ElementInstanceWaitStateFilter toElementInstanceWaitStateFilter(
      final io.camunda.gateway.protocol.model.simple.@Nullable ElementInstanceWaitStateFilter
          filter) {
    final var filterModel = ElementInstanceWaitStateFilter.Builder.create().build();
    if (filter != null) {
      ofNullable(filter.getElementInstanceKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::elementInstanceKey);
      ofNullable(filter.getProcessInstanceKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::processInstanceKey);
      ofNullable(filter.getRootProcessInstanceKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::rootProcessInstanceKey);
      ofNullable(filter.getElementId())
          .map(SimpleSearchQueryMapper::getStringFilter)
          .ifPresent(filterModel::elementId);
      ofNullable(filter.getElementType())
          .map(type -> AdvancedWaitStateElementTypeFilter.Builder.create().$eq(type).build())
          .ifPresent(filterModel::elementType);
      ofNullable(filter.getWaitStateType())
          .map(type -> AdvancedWaitStateTypeFilter.Builder.create().$eq(type).build())
          .ifPresent(filterModel::waitStateType);
    }
    return filterModel;
  }

  public static io.camunda.gateway.protocol.model.IncidentFilter toIncidentFilter(
      final @Nullable IncidentFilter filter) {
    final var filterModel =
        io.camunda.gateway.protocol.model.IncidentFilter.Builder.create().build();
    if (filter != null) {
      ofNullable(filter.getProcessDefinitionId())
          .map(SimpleSearchQueryMapper::getStringFilter)
          .ifPresent(filterModel::processDefinitionId);
      ofNullable(filter.getErrorType())
          .map(e -> AdvancedIncidentErrorTypeFilter.Builder.create().$eq(e).build())
          .ifPresent(filterModel::errorType);
      ofNullable(filter.getErrorMessage())
          .map(SimpleSearchQueryMapper::getStringFilter)
          .ifPresent(filterModel::errorMessage);
      ofNullable(filter.getElementId())
          .map(SimpleSearchQueryMapper::getStringFilter)
          .ifPresent(filterModel::elementId);
      ofNullable(filter.getCreationTime())
          .map(SimpleSearchQueryMapper::getDateTimeFilter)
          .ifPresent(filterModel::creationTime);
      ofNullable(filter.getState())
          .map(s -> AdvancedIncidentStateFilter.Builder.create().$eq(s).build())
          .ifPresent(filterModel::state);
      ofNullable(filter.getTenantId())
          .map(SimpleSearchQueryMapper::getStringFilter)
          .ifPresent(filterModel::tenantId);
      ofNullable(filter.getIncidentKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::incidentKey);
      ofNullable(filter.getProcessDefinitionKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::processDefinitionKey);
      ofNullable(filter.getProcessInstanceKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::processInstanceKey);
      ofNullable(filter.getElementInstanceKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::elementInstanceKey);
      ofNullable(filter.getJobKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::jobKey);
    }
    return filterModel;
  }

  public static io.camunda.gateway.protocol.model.ProcessInstanceFilter toProcessInstanceFilter(
      final io.camunda.gateway.protocol.model.simple.@Nullable ProcessInstanceFilter filter) {
    final var filterModel =
        io.camunda.gateway.protocol.model.ProcessInstanceFilter.Builder.create().build();
    if (filter != null) {
      mapProcessInstanceFilterFields(filter, filterModel);
      ofNullable(filter.get$Or())
          .filter(not(List::isEmpty))
          .ifPresent(
              orGroups ->
                  filterModel.$or(
                      orGroups.stream()
                          .map(
                              fields -> {
                                final var mapped =
                                    ProcessInstanceFilterFields.Builder.create().build();
                                mapProcessInstanceFilterFields(fields, mapped);
                                return mapped;
                              })
                          .toList()));
    }
    return filterModel;
  }

  private static void mapProcessInstanceFilterFields(
      final io.camunda.gateway.protocol.model.simple.ProcessInstanceFilter source,
      final io.camunda.gateway.protocol.model.ProcessInstanceFilterFields target) {
    mapProcessInstanceFilterFields(toProcessInstanceFilterFields(source), target);
  }

  private static void mapProcessInstanceFilterFields(
      final io.camunda.gateway.protocol.model.simple.ProcessInstanceFilterFields source,
      final io.camunda.gateway.protocol.model.ProcessInstanceFilterFields target) {
    ofNullable(source.getStartDate())
        .map(SimpleSearchQueryMapper::getDateTimeFilter)
        .ifPresent(target::startDate);
    ofNullable(source.getEndDate())
        .map(SimpleSearchQueryMapper::getDateTimeFilter)
        .ifPresent(target::endDate);
    ofNullable(source.getState())
        .map(state -> AdvancedProcessInstanceStateFilter.Builder.create().$eq(state).build())
        .ifPresent(target::state);

    ofNullable(source.getHasIncident()).ifPresent(target::hasIncident);

    ofNullable(source.getTenantId())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::tenantId);

    ofNullable(source.getVariables())
        .filter(not(List::isEmpty))
        .map(SimpleSearchQueryMapper::mapVariableValueFilterProperties)
        .ifPresent(target::variables);

    ofNullable(source.getProcessInstanceKey())
        .map(SimpleSearchQueryMapper::getBasicStringFilter)
        .ifPresent(target::processInstanceKey);
    ofNullable(source.getParentProcessInstanceKey())
        .map(SimpleSearchQueryMapper::getBasicStringFilter)
        .ifPresent(target::parentProcessInstanceKey);
    ofNullable(source.getParentElementInstanceKey())
        .map(SimpleSearchQueryMapper::getBasicStringFilter)
        .ifPresent(target::parentElementInstanceKey);

    ofNullable(source.getBatchOperationKey())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::batchOperationKey);
    ofNullable(source.getBatchOperationId())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::batchOperationId);
    ofNullable(source.getErrorMessage())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::errorMessage);
    ofNullable(source.getHasRetriesLeft()).ifPresent(target::hasRetriesLeft);
    ofNullable(source.getElementInstanceState())
        .map(state -> AdvancedElementInstanceStateFilter.Builder.create().$eq(state).build())
        .ifPresent(target::elementInstanceState);
    ofNullable(source.getElementId())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::elementId);
    ofNullable(source.getHasElementInstanceIncident())
        .ifPresent(target::hasElementInstanceIncident);
    ofNullable(source.getIncidentErrorHashCode())
        .map(SimpleSearchQueryMapper::getIntegerFilter)
        .ifPresent(target::incidentErrorHashCode);

    ofNullable(source.getTags()).filter(not(Set::isEmpty)).ifPresent(target::tags);

    ofNullable(source.getProcessDefinitionId())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::processDefinitionId);
    ofNullable(source.getProcessDefinitionName())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::processDefinitionName);
    ofNullable(source.getProcessDefinitionVersion())
        .map(SimpleSearchQueryMapper::getIntegerFilter)
        .ifPresent(target::processDefinitionVersion);
    ofNullable(source.getProcessDefinitionVersionTag())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::processDefinitionVersionTag);
    ofNullable(source.getProcessDefinitionKey())
        .map(SimpleSearchQueryMapper::getBasicStringFilter)
        .ifPresent(target::processDefinitionKey);
  }

  private static io.camunda.gateway.protocol.model.simple.ProcessInstanceFilterFields
      toProcessInstanceFilterFields(
          final io.camunda.gateway.protocol.model.simple.ProcessInstanceFilter source) {
    final var fields = new io.camunda.gateway.protocol.model.simple.ProcessInstanceFilterFields();
    if (source == null) {
      return fields;
    }

    fields
        .startDate(source.getStartDate())
        .endDate(source.getEndDate())
        .state(source.getState())
        .hasIncident(source.getHasIncident())
        .tenantId(source.getTenantId())
        .variables(source.getVariables())
        .processInstanceKey(source.getProcessInstanceKey())
        .parentProcessInstanceKey(source.getParentProcessInstanceKey())
        .parentElementInstanceKey(source.getParentElementInstanceKey())
        .batchOperationId(source.getBatchOperationId())
        .batchOperationKey(source.getBatchOperationKey())
        .errorMessage(source.getErrorMessage())
        .hasRetriesLeft(source.getHasRetriesLeft())
        .elementInstanceState(source.getElementInstanceState())
        .elementId(source.getElementId())
        .hasElementInstanceIncident(source.getHasElementInstanceIncident())
        .incidentErrorHashCode(source.getIncidentErrorHashCode())
        .tags(source.getTags())
        .processDefinitionId(source.getProcessDefinitionId())
        .processDefinitionName(source.getProcessDefinitionName())
        .processDefinitionVersion(source.getProcessDefinitionVersion())
        .processDefinitionVersionTag(source.getProcessDefinitionVersionTag())
        .processDefinitionKey(source.getProcessDefinitionKey());

    return fields;
  }

  public static io.camunda.gateway.protocol.model.ProcessDefinitionFilter toProcessDefinitionFilter(
      final io.camunda.gateway.protocol.model.simple.@Nullable ProcessDefinitionFilter filter) {
    final var filterModel =
        io.camunda.gateway.protocol.model.ProcessDefinitionFilter.Builder.create().build();
    if (filter != null) {
      mapProcessDefinitionFilterFields(toProcessDefinitionFilterFields(filter), filterModel);
      ofNullable(filter.getIsLatestVersion()).ifPresent(filterModel::isLatestVersion);
      ofNullable(filter.get$Or())
          .filter(not(List::isEmpty))
          .ifPresent(
              orGroups ->
                  filterModel.$or(
                      orGroups.stream()
                          .map(
                              fields -> {
                                final var mapped =
                                    ProcessDefinitionFilterFields.Builder.create().build();
                                mapProcessDefinitionFilterFields(fields, mapped);
                                return mapped;
                              })
                          .toList()));
    }
    return filterModel;
  }

  private static io.camunda.gateway.protocol.model.simple.ProcessDefinitionFilterFields
      toProcessDefinitionFilterFields(
          final io.camunda.gateway.protocol.model.simple.ProcessDefinitionFilter source) {
    return new io.camunda.gateway.protocol.model.simple.ProcessDefinitionFilterFields()
        .name(source.getName())
        .resourceName(source.getResourceName())
        .version(source.getVersion())
        .versionTag(source.getVersionTag())
        .processDefinitionId(source.getProcessDefinitionId())
        .tenantId(source.getTenantId())
        .processDefinitionKey(source.getProcessDefinitionKey())
        .hasStartForm(source.getHasStartForm());
  }

  private static void mapProcessDefinitionFilterFields(
      final io.camunda.gateway.protocol.model.simple.ProcessDefinitionFilterFields source,
      final ProcessDefinitionFilterFields target) {
    ofNullable(source.getName())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::name);
    ofNullable(source.getResourceName()).ifPresent(target::resourceName);
    ofNullable(source.getVersion()).ifPresent(target::version);
    ofNullable(source.getVersionTag()).ifPresent(target::versionTag);
    ofNullable(source.getProcessDefinitionId())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::processDefinitionId);
    ofNullable(source.getTenantId()).ifPresent(target::tenantId);
    ofNullable(source.getProcessDefinitionKey()).ifPresent(target::processDefinitionKey);
    ofNullable(source.getHasStartForm()).ifPresent(target::hasStartForm);
  }

  public static io.camunda.gateway.protocol.model.VariableFilter toVariableFilter(
      final io.camunda.gateway.protocol.model.simple.@Nullable VariableFilter filter) {
    final var filterModel =
        io.camunda.gateway.protocol.model.VariableFilter.Builder.create().build();
    if (filter != null) {
      ofNullable(filter.getName())
          .map(SimpleSearchQueryMapper::getStringFilter)
          .ifPresent(filterModel::name);
      ofNullable(filter.getValue())
          .map(SimpleSearchQueryMapper::getStringFilter)
          .ifPresent(filterModel::value);
      ofNullable(filter.getTenantId()).ifPresent(filterModel::tenantId);
      ofNullable(filter.getIsTruncated()).ifPresent(filterModel::isTruncated);
      ofNullable(filter.getVariableKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::variableKey);
      ofNullable(filter.getScopeKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::scopeKey);
      ofNullable(filter.getProcessInstanceKey())
          .map(SimpleSearchQueryMapper::getBasicStringFilter)
          .ifPresent(filterModel::processInstanceKey);
    }
    return filterModel;
  }

  public static io.camunda.gateway.protocol.model.UserTaskFilter toUserTaskFilter(
      final io.camunda.gateway.protocol.model.simple.@Nullable UserTaskFilter filter) {
    final var filterModel =
        io.camunda.gateway.protocol.model.UserTaskFilter.Builder.create().build();
    if (filter != null) {
      mapUserTaskFilterFields(filter, filterModel);
      ofNullable(filter.get$Or())
          .filter(not(List::isEmpty))
          .ifPresent(
              orGroups ->
                  filterModel.$or(
                      orGroups.stream()
                          .map(
                              fields -> {
                                final var mapped = UserTaskFilterFields.Builder.create().build();
                                mapUserTaskFilterFields(fields, mapped);
                                return mapped;
                              })
                          .toList()));
    }
    return filterModel;
  }

  private static void mapUserTaskFilterFields(
      final io.camunda.gateway.protocol.model.simple.UserTaskFilter source,
      final io.camunda.gateway.protocol.model.UserTaskFilterFields target) {
    mapUserTaskFilterFields(toUserTaskFilterFields(source), target);
  }

  private static void mapUserTaskFilterFields(
      final io.camunda.gateway.protocol.model.simple.UserTaskFilterFields source,
      final io.camunda.gateway.protocol.model.UserTaskFilterFields target) {
    ofNullable(source.getState())
        .map(
            s ->
                io.camunda.gateway.protocol.model.AdvancedUserTaskStateFilter.Builder.create()
                    .$eq(s)
                    .build())
        .ifPresent(target::state);
    ofNullable(source.getAssignee())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::assignee);
    ofNullable(source.getBusinessId())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::businessId);
    ofNullable(source.getDisplayName())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::displayName);
    ofNullable(source.getPriority())
        .map(SimpleSearchQueryMapper::getIntegerFilter)
        .ifPresent(target::priority);
    ofNullable(source.getIsSuspended()).ifPresent(target::isSuspended);
    ofNullable(source.getElementId()).ifPresent(target::elementId);
    ofNullable(source.getName())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::name);
    ofNullable(source.getCandidateGroup())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::candidateGroup);
    ofNullable(source.getCandidateUser())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::candidateUser);
    ofNullable(source.getTenantId())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::tenantId);
    ofNullable(source.getProcessDefinitionId())
        .map(SimpleSearchQueryMapper::getStringFilter)
        .ifPresent(target::processDefinitionId);
    ofNullable(source.getCreationDate())
        .map(SimpleSearchQueryMapper::getDateTimeFilter)
        .ifPresent(target::creationDate);
    ofNullable(source.getCompletionDate())
        .map(SimpleSearchQueryMapper::getDateTimeFilter)
        .ifPresent(target::completionDate);
    ofNullable(source.getFollowUpDate())
        .map(SimpleSearchQueryMapper::getDateTimeFilter)
        .ifPresent(target::followUpDate);
    ofNullable(source.getDueDate())
        .map(SimpleSearchQueryMapper::getDateTimeFilter)
        .ifPresent(target::dueDate);
    ofNullable(source.getProcessInstanceVariables())
        .map(SimpleSearchQueryMapper::mapVariableValueFilterProperties)
        .ifPresent(target::processInstanceVariables);
    ofNullable(source.getLocalVariables())
        .map(SimpleSearchQueryMapper::mapVariableValueFilterProperties)
        .ifPresent(target::localVariables);
    ofNullable(source.getUserTaskKey()).ifPresent(target::userTaskKey);
    ofNullable(source.getProcessDefinitionKey())
        .map(SimpleSearchQueryMapper::getBasicStringFilter)
        .ifPresent(target::processDefinitionKey);
    ofNullable(source.getProcessInstanceKey())
        .map(SimpleSearchQueryMapper::getBasicStringFilter)
        .ifPresent(target::processInstanceKey);
    ofNullable(source.getRootProcessInstanceKey())
        .map(SimpleSearchQueryMapper::getBasicStringFilter)
        .ifPresent(target::rootProcessInstanceKey);
    ofNullable(source.getElementInstanceKey()).ifPresent(target::elementInstanceKey);
    ofNullable(source.getTags()).ifPresent(target::tags);
  }

  private static io.camunda.gateway.protocol.model.simple.UserTaskFilterFields
      toUserTaskFilterFields(final io.camunda.gateway.protocol.model.simple.UserTaskFilter source) {
    final var fields = new io.camunda.gateway.protocol.model.simple.UserTaskFilterFields();
    if (source == null) {
      return fields;
    }

    fields
        .state(source.getState())
        .assignee(source.getAssignee())
        .businessId(source.getBusinessId())
        .displayName(source.getDisplayName())
        .priority(source.getPriority())
        .isSuspended(source.getIsSuspended())
        .elementId(source.getElementId())
        .name(source.getName())
        .candidateGroup(source.getCandidateGroup())
        .candidateUser(source.getCandidateUser())
        .tenantId(source.getTenantId())
        .processDefinitionId(source.getProcessDefinitionId())
        .creationDate(source.getCreationDate())
        .completionDate(source.getCompletionDate())
        .followUpDate(source.getFollowUpDate())
        .dueDate(source.getDueDate())
        .processInstanceVariables(source.getProcessInstanceVariables())
        .localVariables(source.getLocalVariables())
        .userTaskKey(source.getUserTaskKey())
        .processDefinitionKey(source.getProcessDefinitionKey())
        .processInstanceKey(source.getProcessInstanceKey())
        .rootProcessInstanceKey(source.getRootProcessInstanceKey())
        .elementInstanceKey(source.getElementInstanceKey())
        .tags(source.getTags());

    return fields;
  }

  public static io.camunda.gateway.protocol.model.ElementInstanceVariableFilter
      toElementInstanceVariableFilter(
          final io.camunda.gateway.protocol.model.simple.@Nullable ElementInstanceVariableFilter
              simple) {
    if (simple == null) {
      return io.camunda.gateway.protocol.model.ElementInstanceVariableFilter.Builder.create()
          .build();
    }

    return io.camunda.gateway.protocol.model.ElementInstanceVariableFilter.Builder.create()
        .name(getStringFilter(simple.getName()))
        .build();
  }

  public static io.camunda.gateway.protocol.model.UserTaskVariableFilter toUserTaskVariableFilter(
      final io.camunda.gateway.protocol.model.simple.@Nullable UserTaskVariableFilter simple) {
    if (simple == null) {
      return io.camunda.gateway.protocol.model.UserTaskVariableFilter.Builder.create().build();
    }

    return io.camunda.gateway.protocol.model.UserTaskVariableFilter.Builder.create()
        .name(getStringFilter(simple.getName()))
        .build();
  }

  public static @Nullable OffsetPagination toOffsetPagination(
      final io.camunda.gateway.protocol.model.simple.@Nullable OffsetPagination simple) {
    if (simple == null) {
      return null;
    }
    return OffsetPagination.Builder.create()
        .from(simple.getFrom())
        .limit(simple.getLimit())
        .build();
  }

  private static @Nullable List<VariableValueFilterProperty> mapVariableValueFilterProperties(
      final @Nullable List<io.camunda.gateway.protocol.model.simple.VariableValueFilterProperty>
          variableFilters) {
    if (variableFilters == null) {
      return null;
    }
    return variableFilters.stream()
        .map(
            simpleVar ->
                VariableValueFilterProperty.Builder.create()
                    .name(simpleVar.getName())
                    .value(AdvancedStringFilter.Builder.create().$eq(simpleVar.getValue()).build())
                    .build())
        .toList();
  }

  private static StringFilterProperty getStringFilter(final @Nullable String value) {
    return AdvancedStringFilter.Builder.create().$eq(value).build();
  }

  private static BasicStringFilterProperty getBasicStringFilter(final @Nullable String value) {
    return BasicStringFilter.Builder.create().$eq(value).build();
  }

  private static io.camunda.gateway.protocol.model.IntegerFilterProperty getIntegerFilter(
      final @Nullable Integer value) {
    return AdvancedIntegerFilter.Builder.create().$eq(value).build();
  }

  private static io.camunda.gateway.protocol.model.@Nullable DateTimeFilterProperty
      getDateTimeFilter(final @Nullable SimpleDateTimeFilterProperty value) {
    if (value == null
        || (value.from() == null || value.from().isBlank())
            && (value.to() == null || value.to().isBlank())) {
      return null;
    }
    final var filterModel = AdvancedDateTimeFilter.Builder.create().build();
    if (value.from() != null && !value.from().isBlank()) {
      filterModel.$gte(value.from());
    }

    if (value.to() != null && !value.to().isBlank()) {
      filterModel.$lt(value.to());
    }
    return filterModel;
  }
}
