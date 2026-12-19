/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mcp.tool.element.instance;

import static io.camunda.gateway.mcp.tool.ToolDescriptions.EVENTUAL_CONSISTENCY_NOTE;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.FILTER_DESCRIPTION;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.PAGE_DESCRIPTION;
import static io.camunda.gateway.mcp.tool.ToolDescriptions.SORT_DESCRIPTION;

import io.camunda.gateway.mapping.http.search.SearchQueryRequestMapper;
import io.camunda.gateway.mapping.http.search.SearchQueryResponseMapper;
import io.camunda.gateway.mcp.config.tool.CamundaMcpTool;
import io.camunda.gateway.mcp.mapper.CallToolResultMapper;
import io.camunda.gateway.protocol.model.ElementInstanceSearchQuerySortRequest;
import io.camunda.gateway.protocol.model.ElementInstanceWaitStateQuerySortRequest;
import io.camunda.gateway.protocol.model.simple.ElementInstanceFilter;
import io.camunda.gateway.protocol.model.simple.ElementInstanceWaitStateFilter;
import io.camunda.gateway.protocol.model.simple.SearchQueryPageRequest;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.spring.utils.PhysicalTenantContext;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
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
      @McpToolParam(description = FILTER_DESCRIPTION, required = false)
          final @Nullable ElementInstanceWaitStateFilter filter,
      @McpToolParam(description = SORT_DESCRIPTION, required = false)
          final @Nullable List<ElementInstanceWaitStateQuerySortRequest> sort,
      @McpToolParam(description = PAGE_DESCRIPTION, required = false)
          final @Nullable SearchQueryPageRequest page) {
    try {
      final var physicalTenantId = PhysicalTenantContext.current();
      if (!isWaitStateTrackingEnabled(physicalTenantId)) {
        return CallToolResultMapper.mapErrorToResult(
            new ServiceException(
                "Wait-state tracking is disabled for this tenant. Check camunda.data.wait-states.enabled.",
                Status.UNAVAILABLE));
      }
      final var query =
          SearchQueryRequestMapper.toElementInstanceWaitStateQuery(filter, page, sort);
      if (query.isLeft()) {
        return CallToolResultMapper.mapProblemToResult(query.getLeft());
      }
      return CallToolResultMapper.from(
          SearchQueryResponseMapper.toElementInstanceWaitStateQueryResult(
              serviceRegistry
                  .elementInstanceServices(physicalTenantId)
                  .searchWaitStates(
                      query.get(), authenticationProvider.getCamundaAuthentication())));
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
      @McpToolParam(description = FILTER_DESCRIPTION, required = false)
          final @Nullable ElementInstanceFilter filter,
      @McpToolParam(description = SORT_DESCRIPTION, required = false)
          final @Nullable List<ElementInstanceSearchQuerySortRequest> sort,
      @McpToolParam(description = PAGE_DESCRIPTION, required = false)
          final @Nullable SearchQueryPageRequest page) {
    try {
      final var query = SearchQueryRequestMapper.toElementInstanceQuery(filter, page, sort);
      if (query.isLeft()) {
        return CallToolResultMapper.mapProblemToResult(query.getLeft());
      }
      return CallToolResultMapper.from(
          SearchQueryResponseMapper.toElementInstanceSearchQueryResponse(
              serviceRegistry
                  .elementInstanceServices(PhysicalTenantContext.current())
                  .search(query.get(), authenticationProvider.getCamundaAuthentication())));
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
