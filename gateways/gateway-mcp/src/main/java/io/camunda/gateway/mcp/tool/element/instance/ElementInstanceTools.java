/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mcp.tool.element.instance;

import static io.camunda.gateway.mcp.tool.ToolDescriptions.ELEMENT_INSTANCE_KEY_DESCRIPTION;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.ELEMENT_INSTANCE_KEY_NOT_NULL_MESSAGE;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.ELEMENT_INSTANCE_KEY_POSITIVE_MESSAGE;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.EVENTUAL_CONSISTENCY_NOTE;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.FILTER_DESCRIPTION;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.PAGE_DESCRIPTION;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.SORT_DESCRIPTION;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.TRUNCATE_VARIABLES_DESCRIPTION;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.VARIABLE_VALUE_RETURN_FORMAT;

import io.camunda.gateway.mapping.http.search.SearchQueryRequestMapper;
import io.camunda.gateway.mapping.http.search.SearchQueryResponseMapper;
import io.camunda.gateway.mcp.config.tool.CamundaMcpTool;
import io.camunda.gateway.mcp.config.tool.McpToolParamsUnwrapped;
import io.camunda.gateway.mcp.mapper.CallToolResultMapper;
import io.camunda.gateway.protocol.model.VariableSearchQuerySortRequest;
import io.camunda.gateway.protocol.model.simple.ElementInstanceSearchQuery;
import io.camunda.gateway.protocol.model.simple.ElementInstanceVariableFilter;
import io.camunda.gateway.protocol.model.simple.ElementInstanceWaitStateQuery;
import io.camunda.gateway.protocol.model.simple.OffsetPagination;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.spring.utils.PhysicalTenantContext;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

@Component
@Validated
@NullMarked
public class ElementInstanceTools {

  private final ServiceRegistry serviceRegistry;
  private final CamundaAuthenticationProvider authenticationProvider;
  private final Environment environment;

  public ElementInstanceTools(
      final ServiceRegistry serviceRegistry,
      final CamundaAuthenticationProvider authenticationProvider,
      final Environment environment) {
    this.serviceRegistry = serviceRegistry;
    this.authenticationProvider = authenticationProvider;
    this.environment = environment;
  }

  @CamundaMcpTool(
      description =
          "Find what active elements are waiting for and since when. Sort by startDate ascending for the oldest waits. "
              + "Older waits may have a null startDate. "
              + EVENTUAL_CONSISTENCY_NOTE,
      annotations = @McpAnnotations(readOnlyHint = true))
  public CallToolResult searchElementInstanceWaitStates(
      @McpToolParamsUnwrapped @Valid final @Nullable ElementInstanceWaitStateQuery query) {
    try {
      final var physicalTenantId = PhysicalTenantContext.current();
      if (!isWaitStateTrackingEnabled(physicalTenantId)) {
        return CallToolResultMapper.mapErrorToResult(
            new ServiceException(
                "Wait-state tracking is disabled for this tenant. Check camunda.data.wait-states.enabled.",
                Status.INVALID_STATE));
      }
      final var waitStateQuery = SearchQueryRequestMapper.toElementInstanceWaitStateQuery(query);
      if (waitStateQuery.isLeft()) {
        return CallToolResultMapper.mapProblemToResult(waitStateQuery.getLeft());
      }
      return CallToolResultMapper.from(
          SearchQueryResponseMapper.toElementInstanceWaitStateQueryResult(
              serviceRegistry
                  .elementInstanceServices(physicalTenantId)
                  .searchWaitStates(
                      waitStateQuery.get(), authenticationProvider.getCamundaAuthentication())));
    } catch (final Exception e) {
      return CallToolResultMapper.mapErrorToResult(e);
    }
  }

  @CamundaMcpTool(
      description =
          "Search active and finished element instances, including their start and end dates, state and incidents. "
              + EVENTUAL_CONSISTENCY_NOTE,
      annotations = @McpAnnotations(readOnlyHint = true))
  public CallToolResult searchElementInstances(
      @McpToolParamsUnwrapped @Valid final @Nullable ElementInstanceSearchQuery query) {
    try {
      final var elementInstanceQuery = SearchQueryRequestMapper.toElementInstanceQuery(query);
      if (elementInstanceQuery.isLeft()) {
        return CallToolResultMapper.mapProblemToResult(elementInstanceQuery.getLeft());
      }
      return CallToolResultMapper.from(
          SearchQueryResponseMapper.toElementInstanceSearchQueryResponse(
              serviceRegistry
                  .elementInstanceServices(PhysicalTenantContext.current())
                  .search(
                      elementInstanceQuery.get(),
                      authenticationProvider.getCamundaAuthentication())));
    } catch (final Exception e) {
      return CallToolResultMapper.mapErrorToResult(e);
    }
  }

  @CamundaMcpTool(
      description =
          "Search the variables visible from an element instance: those of its own scope and of every enclosing scope "
              + "(sub-processes, the process instance). Returns deduplicated variables where the innermost scope wins. "
              + VARIABLE_VALUE_RETURN_FORMAT
              + " "
              + EVENTUAL_CONSISTENCY_NOTE,
      annotations = @McpAnnotations(readOnlyHint = true))
  public CallToolResult searchElementInstanceVariables(
      @McpToolParam(description = ELEMENT_INSTANCE_KEY_DESCRIPTION)
          @NotNull(message = ELEMENT_INSTANCE_KEY_NOT_NULL_MESSAGE)
          @Positive(message = ELEMENT_INSTANCE_KEY_POSITIVE_MESSAGE)
          final Long elementInstanceKey,
      @McpToolParam(description = FILTER_DESCRIPTION, required = false)
          final @Nullable ElementInstanceVariableFilter filter,
      @McpToolParam(description = SORT_DESCRIPTION, required = false)
          final @Nullable List<VariableSearchQuerySortRequest> sort,
      @McpToolParam(description = PAGE_DESCRIPTION, required = false)
          final @Nullable OffsetPagination page,
      @McpToolParam(description = TRUNCATE_VARIABLES_DESCRIPTION, required = false)
          final @Nullable Boolean truncateValues) {
    try {
      final var variableQuery =
          SearchQueryRequestMapper.toElementInstanceEffectiveVariableQuery(filter, page, sort);
      if (variableQuery.isLeft()) {
        return CallToolResultMapper.mapProblemToResult(variableQuery.getLeft());
      }

      final boolean shouldTruncate = truncateValues == null || truncateValues;
      return CallToolResultMapper.from(
          SearchQueryResponseMapper.toVariableSearchQueryResponse(
              serviceRegistry
                  .elementInstanceServices(PhysicalTenantContext.current())
                  .searchEffectiveVariables(
                      elementInstanceKey,
                      variableQuery.get(),
                      authenticationProvider.getCamundaAuthentication()),
              shouldTruncate));
    } catch (final Exception e) {
      return CallToolResultMapper.mapErrorToResult(e);
    }
  }

  private boolean isWaitStateTrackingEnabled(final String physicalTenantId) {
    return environment.getProperty(
        "camunda.physical-tenants.%s.data.wait-states.enabled".formatted(physicalTenantId),
        Boolean.class,
        environment.getProperty("camunda.data.wait-states.enabled", Boolean.class, true));
  }
}
