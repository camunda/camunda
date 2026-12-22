/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import static io.camunda.optimize.tomcat.OptimizeResourceConstants.REST_API_PATH;

import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.MemberSearchResult;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.security.access.MappingRuleAdminService;
import io.camunda.optimize.service.security.access.RoleAdminService;
import io.camunda.security.api.model.authz.EntityType;
import jakarta.validation.Valid;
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

@RestController
@Conditional(CslAccessStoreCondition.class)
@RequestMapping(REST_API_PATH + RoleAdminRestService.ROLE_ADMIN_PATH)
public class RoleAdminRestService {

  public static final String ROLE_ADMIN_PATH = "/admin/roles";

  private final RoleAdminService service;
  private final MappingRuleAdminService mappingRuleService;

  public RoleAdminRestService(
      final RoleAdminService service, final MappingRuleAdminService mappingRuleService) {
    this.service = service;
    this.mappingRuleService = mappingRuleService;
  }

  @PostMapping("/search")
  public SearchQueryResult<RoleDto> getRoles(
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return service.getRoles(query);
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

  @PutMapping("/{roleId}")
  public RoleDto updateRole(@PathVariable final String roleId, @RequestBody final RoleDto role) {
    return service.updateRole(new RoleDto(roleId, role.name(), role.description()));
  }

  @DeleteMapping("/{roleId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteRole(@PathVariable final String roleId) {
    service.deleteRole(roleId);
  }

  @PostMapping("/{roleId}/{memberType:users|clients|groups}/search")
  public SearchQueryResult<MemberSearchResult> getMembers(
      @PathVariable final String roleId,
      @PathVariable final String memberType,
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return service
        .getMembers(roleId, AdminMemberPaths.memberType(memberType), query)
        .map(member -> MemberSearchResult.of(member.memberType(), member.memberId()));
  }

  @PostMapping("/{roleId}/mapping-rules/search")
  public SearchQueryResult<MappingRuleDto> getMappingRules(
      @PathVariable final String roleId,
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return mappingRuleService.getMappingRules(
        service.getMemberIds(roleId, EntityType.MAPPING_RULE), query);
  }

  @PutMapping("/{roleId}/{memberType:users|clients|groups|mapping-rules}/{memberId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void addMember(
      @PathVariable final String roleId,
      @PathVariable final String memberType,
      @PathVariable final String memberId) {
    service.addMember(roleId, AdminMemberPaths.memberType(memberType), memberId);
  }

  @DeleteMapping("/{roleId}/{memberType:users|clients|groups|mapping-rules}/{memberId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void removeMember(
      @PathVariable final String roleId,
      @PathVariable final String memberType,
      @PathVariable final String memberId) {
    service.removeMember(roleId, AdminMemberPaths.memberType(memberType), memberId);
  }
}
