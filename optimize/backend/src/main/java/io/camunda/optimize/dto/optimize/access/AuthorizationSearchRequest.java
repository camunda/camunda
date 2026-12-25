/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.dto.optimize.access;

import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import java.util.List;

/** The filters of an authorization search; a null filter, or no resource id, does not filter. */
public record AuthorizationSearchRequest(
    AuthorizationOwnerType ownerType, String ownerId, List<String> resourceIds) {

  public AuthorizationSearchRequest {
    resourceIds = resourceIds == null ? List.of() : resourceIds;
  }
}
