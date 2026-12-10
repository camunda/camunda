/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static io.camunda.optimize.tomcat.OptimizeResourceConstants.REST_API_PATH;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.service.security.access.AuthorizationAdminService;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import java.util.List;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Conditional(CslAccessStoreCondition.class)
@RequestMapping(REST_API_PATH + AuthorizationAdminRestService.AUTHORIZATION_ADMIN_PATH)
public class AuthorizationAdminRestService {

  public static final String AUTHORIZATION_ADMIN_PATH = "/admin/authorizations";

  private final AuthorizationAdminService service;

  public AuthorizationAdminRestService(final AuthorizationAdminService service) {
    this.service = service;
  }

  /** Like the Orchestration Cluster's authorization search, with the filters at the top level. */
  @PostMapping("/search")
  public AuthorizationSearchResponse search(
      @RequestBody(required = false) final AuthorizationSearchRequest request) {
    if (request == null) {
      return new AuthorizationSearchResponse(service.search(null, null, List.of()));
    }
    return new AuthorizationSearchResponse(
        service.search(
            request.ownerType(),
            request.ownerId(),
            request.resourceIds() == null ? List.of() : request.resourceIds()));
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public AuthorizationDto grant(@RequestBody final GrantRequest request) {
    return service.grant(request.ownerType(), request.ownerId(), request.component());
  }

  @DeleteMapping("/{authorizationId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void revoke(@PathVariable final String authorizationId) {
    service.revoke(authorizationId);
  }

  public record GrantRequest(AuthorizationOwnerType ownerType, String ownerId, String component) {}

  public record AuthorizationSearchRequest(
      AuthorizationOwnerType ownerType, String ownerId, List<String> resourceIds) {}

  public record AuthorizationSearchResponse(List<AuthorizationDto> items) {}
}
