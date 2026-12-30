/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.service.security.migration.Finding.Severity;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What the store should hold for the access that Management Identity grants, and what to tell the
 * operator. Entities are keyed by their store id.
 */
public record Plan(
    Map<String, RoleDto> roles,
    Map<String, GroupDto> groups,
    Map<String, TenantDto> tenants,
    Map<String, MappingRuleDto> mappingRules,
    Map<String, AuthorizationDto> authorizations,
    Set<Member> members,
    List<Finding> findings,
    List<AccessReport.PrincipalAccess> access) {

  public boolean hasBlocker() {
    return findings.stream().anyMatch(finding -> finding.severity() == Severity.BLOCKER);
  }

  public enum ParentKind {
    ROLE,
    GROUP,
    TENANT
  }

  public record Member(ParentKind parentKind, String parentId, EntityType type, String memberId) {}
}
