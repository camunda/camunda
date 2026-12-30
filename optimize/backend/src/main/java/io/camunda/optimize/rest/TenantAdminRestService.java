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
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.service.security.access.CslAccessStoreCondition;
import io.camunda.optimize.service.security.access.MappingRuleAdminService;
import io.camunda.optimize.service.security.access.RoleAdminService;
import io.camunda.optimize.service.security.access.TenantAdminService;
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
@RequestMapping(REST_API_PATH + TenantAdminRestService.TENANT_ADMIN_PATH)
public class TenantAdminRestService {

  public static final String TENANT_ADMIN_PATH = "/admin/tenants";

  private final TenantAdminService service;
  private final RoleAdminService roleService;
  private final MappingRuleAdminService mappingRuleService;

  public TenantAdminRestService(
      final TenantAdminService service,
      final RoleAdminService roleService,
      final MappingRuleAdminService mappingRuleService) {
    this.service = service;
    this.roleService = roleService;
    this.mappingRuleService = mappingRuleService;
  }

  @PostMapping("/search")
  public SearchQueryResult<TenantDto> getTenants(
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return service.getTenants(query);
  }

  @GetMapping("/{tenantId}")
  public TenantDto getTenant(@PathVariable final String tenantId) {
    return service.getTenant(tenantId);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public TenantDto createTenant(@RequestBody final TenantDto tenant) {
    return service.createTenant(tenant);
  }

  @PutMapping("/{tenantId}")
  public TenantDto updateTenant(
      @PathVariable final String tenantId, @RequestBody final TenantDto tenant) {
    return service.updateTenant(new TenantDto(tenantId, tenant.name(), tenant.description()));
  }

  @DeleteMapping("/{tenantId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void deleteTenant(@PathVariable final String tenantId) {
    service.deleteTenant(tenantId);
  }

  @PostMapping("/{tenantId}/{memberType:users|clients|groups}/search")
  public SearchQueryResult<MemberSearchResult> getMembers(
      @PathVariable final String tenantId,
      @PathVariable final String memberType,
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return service
        .getMembers(tenantId, AdminMemberPaths.memberType(memberType), query)
        .map(member -> MemberSearchResult.of(member.memberType(), member.memberId()));
  }

  @PostMapping("/{tenantId}/roles/search")
  public SearchQueryResult<RoleDto> getRoles(
      @PathVariable final String tenantId,
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return roleService.getRoles(service.getMemberIds(tenantId, EntityType.ROLE), query);
  }

  @PostMapping("/{tenantId}/mapping-rules/search")
  public SearchQueryResult<MappingRuleDto> getMappingRules(
      @PathVariable final String tenantId,
      @Valid @RequestBody(required = false) final SearchQueryRequest query) {
    return mappingRuleService.getMappingRules(
        service.getMemberIds(tenantId, EntityType.MAPPING_RULE), query);
  }

  @PutMapping("/{tenantId}/{memberType:users|clients|groups|roles|mapping-rules}/{memberId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void addMember(
      @PathVariable final String tenantId,
      @PathVariable final String memberType,
      @PathVariable final String memberId) {
    service.addMember(tenantId, AdminMemberPaths.memberType(memberType), memberId);
  }

  @DeleteMapping("/{tenantId}/{memberType:users|clients|groups|roles|mapping-rules}/{memberId}")
  @ResponseStatus(HttpStatus.NO_CONTENT)
  public void removeMember(
      @PathVariable final String tenantId,
      @PathVariable final String memberType,
      @PathVariable final String memberId) {
    service.removeMember(tenantId, AdminMemberPaths.memberType(memberType), memberId);
  }
}
