/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static io.camunda.optimize.rest.security.csl.OptimizeAdminAccessInterceptor.ADMIN_PATH;

import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.rest.security.csl.OptimizeAdminAccessInterceptor;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.security.access.RoleAdminService;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Manages the roles of Optimize's access store and their members.
 *
 * <p>Every call requires {@code optimize-admin}, enforced by {@link
 * OptimizeAdminAccessInterceptor}. Not documented until the store becomes the default.
 */
@RestController
@Conditional(CslAccessStoreCondition.class)
@RequestMapping(ADMIN_PATH + "/roles")
public class RoleAdminRestService {

  private final RoleAdminService service;

  public RoleAdminRestService(final RoleAdminService service) {
    this.service = service;
  }

  @GetMapping
  public List<RoleDto> getRoles() {
    return service.getRoles();
  }

  @GetMapping("/{roleId}")
  public RoleDto getRole(@PathVariable final String roleId) {
    return service.getRole(roleId);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public RoleDto createRole(@RequestBody final RoleDto role) {
    return service.createRole(role);
  }

  @DeleteMapping("/{roleId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteRole(@PathVariable final String roleId) {
    service.deleteRole(roleId);
  }

  @GetMapping("/{roleId}/members")
  public List<RoleMemberDto> getMembers(@PathVariable final String roleId) {
    return service.getMembers(roleId);
  }

  @PutMapping("/{roleId}/members/{memberType}/{memberId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void addMember(
      @PathVariable final String roleId,
      @PathVariable final EntityType memberType,
      @PathVariable final String memberId) {
    service.addMember(roleId, memberType, memberId);
  }

  @DeleteMapping("/{roleId}/members/{memberType}/{memberId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void removeMember(
      @PathVariable final String roleId,
      @PathVariable final EntityType memberType,
      @PathVariable final String memberId) {
    service.removeMember(roleId, memberType, memberId);
  }
}
