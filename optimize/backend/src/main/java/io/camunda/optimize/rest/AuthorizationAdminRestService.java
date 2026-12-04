/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static io.camunda.optimize.rest.security.csl.OptimizeAdminAccessInterceptor.ADMIN_PATH;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.rest.security.csl.OptimizeAdminAccessInterceptor;
import io.camunda.optimize.service.security.access.AuthorizationAdminService;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import java.util.List;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Grants and revokes ACCESS on the {@code optimize} and {@code optimize-admin} components while
 * Optimize's access store decides access.
 *
 * <p>Every call requires {@code optimize-admin}, enforced by {@link
 * OptimizeAdminAccessInterceptor}. Not documented until the store becomes the default.
 */
@RestController
@Conditional(CslAccessStoreCondition.class)
@RequestMapping(ADMIN_PATH + "/authorizations")
public class AuthorizationAdminRestService {

  private final AuthorizationAdminService service;

  public AuthorizationAdminRestService(final AuthorizationAdminService service) {
    this.service = service;
  }

  @GetMapping
  public List<AuthorizationDto> getAuthorizations() {
    return service.getAuthorizations();
  }

  /**
   * The owner is in the body, not in the path: the id of a group from a groups claim can hold a
   * slash, which a path segment cannot carry.
   */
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
}
