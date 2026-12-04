/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.core.auth.MappingRuleMatcher;
import io.camunda.security.core.oidc.OidcGroupsExtractor;
import io.camunda.security.core.port.out.MembershipPort;
import io.camunda.security.core.port.out.MembershipQuery;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Resolves who a principal is from Optimize's access store: the mapping rules its token matches,
 * its groups and its roles. CSL then looks up the grants of the principal and all of these.
 *
 * <p>Groups come from the token's groups claim when CSL has one configured; without it a principal
 * has no groups, as Optimize stores none yet. Tenants stay empty until Optimize stores tenant
 * memberships.
 */
public final class StoreMembershipAdapter implements MembershipPort {

  private final MappingRuleRepository mappingRuleRepository;
  private final RoleRepository roleRepository;
  private final OidcGroupsExtractor groupsExtractor;

  public StoreMembershipAdapter(
      final MappingRuleRepository mappingRuleRepository,
      final RoleRepository roleRepository,
      final CamundaSecurityLibraryProperties securityProperties) {
    this.mappingRuleRepository = mappingRuleRepository;
    this.roleRepository = roleRepository;
    final var oidc = securityProperties.getAuthentication().getOidc();
    groupsExtractor =
        oidc.isGroupsClaimConfigured() ? new OidcGroupsExtractor(oidc.getGroupsClaim()) : null;
  }

  @Override
  public List<String> mappingRuleIds(final MembershipQuery query) {
    if (query.tokenClaims() == null) {
      return List.of();
    }
    return MappingRuleMatcher.matchingRules(
            mappingRuleRepository.getAll().stream(), query.tokenClaims())
        .map(MappingRuleDto::mappingRuleId)
        .toList();
  }

  @Override
  public List<String> groupIds(final MembershipQuery query) {
    if (groupsExtractor == null || query.tokenClaims() == null) {
      return List.of();
    }
    return groupsExtractor.extract(query.tokenClaims());
  }

  @Override
  public List<String> roleIds(final MembershipQuery query) {
    final Set<String> roleIds = new HashSet<>();
    if (query.principalId() != null) {
      final EntityType principalType =
          query.principalType() == PrincipalType.CLIENT ? EntityType.CLIENT : EntityType.USER;
      roleIds.addAll(
          roleRepository.getRoleIdsOfMembers(principalType, List.of(query.principalId())));
    }
    roleIds.addAll(
        roleRepository.getRoleIdsOfMembers(
            EntityType.GROUP, Objects.requireNonNullElse(query.resolvedGroupIds(), List.of())));
    roleIds.addAll(
        roleRepository.getRoleIdsOfMembers(
            EntityType.MAPPING_RULE,
            Objects.requireNonNullElse(query.resolvedMappingRuleIds(), List.of())));
    return List.copyOf(roleIds);
  }

  @Override
  public List<String> tenantIds(final MembershipQuery query) {
    return List.of();
  }
}
