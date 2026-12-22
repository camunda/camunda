/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.util.definition;

import io.camunda.optimize.dto.optimize.DefinitionOptimizeResponseDto;
import io.camunda.optimize.dto.optimize.SimpleDefinitionDto;
import io.camunda.optimize.dto.optimize.TenantDto;
import java.util.List;
import java.util.Map;

public interface DataSourceDefinitionAuthorizationService {

  boolean isAuthorizedToAccessDefinition(final String definitionKey, final List<String> tenantIds);

  List<TenantDto> resolveAuthorizedTenantsForProcess(
      final Map<String, TenantDto> authorizedTenantsById, final List<String> tenantIds);

  boolean isAuthorizedToAccessDefinition(
      final String tenantId, final SimpleDefinitionDto definition);

  <T extends DefinitionOptimizeResponseDto> boolean isAuthorizedToAccessDefinition(
      final T definition);
}
