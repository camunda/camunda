/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mcp.tool.element.instance;

import static io.camunda.gateway.mcp.tool.ToolDescriptions.EVENTUAL_CONSISTENCY_NOTE;

import io.camunda.gateway.mapping.http.search.SearchQueryRequestMapper;
import io.camunda.gateway.mapping.http.search.SearchQueryResponseMapper;
import io.camunda.gateway.mcp.config.tool.CamundaMcpTool;
import io.camunda.gateway.mcp.config.tool.McpToolParamsUnwrapped;
import io.camunda.gateway.mcp.mapper.CallToolResultMapper;
import io.camunda.gateway.protocol.model.simple.ElementInstanceSearchQuery;
import io.camunda.gateway.protocol.model.simple.ElementInstanceWaitStateQuery;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.spring.utils.PhysicalTenantContext;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import jakarta.validation.Valid;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.mcp.annotation.McpTool.McpAnnotations;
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

  private boolean isWaitStateTrackingEnabled(final String physicalTenantId) {
    return environment.getProperty(
        "camunda.physical-tenants.%s.data.wait-states.enabled".formatted(physicalTenantId),
        Boolean.class,
        environment.getProperty("camunda.data.wait-states.enabled", Boolean.class, true));
  }
}
