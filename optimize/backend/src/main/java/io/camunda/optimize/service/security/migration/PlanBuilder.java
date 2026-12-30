/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.initializedAuthorization;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.service.security.migration.Plan.Member;
import io.camunda.optimize.service.security.migration.Plan.ParentKind;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Collects the content of a {@link Plan} and the findings for the operator while it is planned. */
final class PlanBuilder {

  private final Map<String, RoleDto> roles = new LinkedHashMap<>();
  private final Map<String, GroupDto> groups = new LinkedHashMap<>();
  private final Map<String, TenantDto> tenants = new LinkedHashMap<>();
  private final Map<String, MappingRuleDto> mappingRules = new LinkedHashMap<>();
  private final Map<String, AuthorizationDto> authorizations = new LinkedHashMap<>();
  private final Set<Member> members = new LinkedHashSet<>();
  private final List<Finding> findings = new ArrayList<>();
  private List<AccessReport.PrincipalAccess> access = List.of();

  void role(final RoleDto role) {
    roles.put(role.roleId(), role);
  }

  void group(final GroupDto group) {
    groups.put(group.groupId(), group);
  }

  void tenant(final TenantDto tenant) {
    tenants.put(tenant.tenantId(), tenant);
  }

  void tenantIfAbsent(final TenantDto tenant) {
    tenants.putIfAbsent(tenant.tenantId(), tenant);
  }

  boolean hasTenant(final String tenantId) {
    return tenants.containsKey(tenantId);
  }

  void mappingRule(final MappingRuleDto mappingRule) {
    mappingRules.put(mappingRule.mappingRuleId(), mappingRule);
  }

  void member(
      final ParentKind parentKind,
      final String parentId,
      final EntityType memberType,
      final String memberId) {
    members.add(new Member(parentKind, parentId, memberType, memberId));
  }

  void grantAccess(
      final AuthorizationOwnerType ownerType, final String ownerId, final String component) {
    final AuthorizationDto grant =
        initializedAuthorization(
            ownerType,
            ownerId,
            AuthorizationResourceType.COMPONENT,
            component,
            Set.of(PermissionType.ACCESS));
    authorizations.put(grant.id(), grant);
  }

  void info(final String template, final Object... args) {
    findings.add(Finding.info(template.formatted(args)));
  }

  void warn(final String template, final Object... args) {
    findings.add(Finding.warn(template.formatted(args)));
  }

  void blocker(final String template, final Object... args) {
    findings.add(Finding.blocker(template.formatted(args)));
  }

  void access(final List<AccessReport.PrincipalAccess> access) {
    this.access = access;
  }

  Plan build() {
    return new Plan(
        roles,
        groups,
        tenants,
        mappingRules,
        authorizations,
        members,
        List.copyOf(findings),
        access);
  }
}
