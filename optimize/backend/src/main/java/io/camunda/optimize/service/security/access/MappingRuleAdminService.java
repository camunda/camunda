/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.SearchQueryRequest;
import io.camunda.optimize.dto.optimize.access.SearchQueryResult;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.util.Collection;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Manages the mapping rules of Optimize's access store. Deleting a mapping rule also deletes the
 * authorizations it owns and its role and group memberships.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class MappingRuleAdminService {

  private final MappingRuleRepository mappingRuleRepository;
  private final RoleRepository roleRepository;
  private final GroupRepository groupRepository;
  private final TenantRepository tenantRepository;
  private final AuthorizationAdminService authorizationAdminService;
  private final AccessStoreValidation validation;

  public MappingRuleAdminService(
      final MappingRuleRepository mappingRuleRepository,
      final RoleRepository roleRepository,
      final GroupRepository groupRepository,
      final TenantRepository tenantRepository,
      final AuthorizationAdminService authorizationAdminService,
      final AccessStoreValidation validation) {
    this.mappingRuleRepository = mappingRuleRepository;
    this.roleRepository = roleRepository;
    this.groupRepository = groupRepository;
    this.tenantRepository = tenantRepository;
    this.authorizationAdminService = authorizationAdminService;
    this.validation = validation;
  }

  public SearchQueryResult<MappingRuleDto> getMappingRules(final SearchQueryRequest query) {
    return mappingRuleRepository.search(SearchQueryRequest.pageOf(query));
  }

  /** One page of the mapping rules with the given ids, such as the members of a group. */
  public SearchQueryResult<MappingRuleDto> getMappingRules(
      final Collection<String> mappingRuleIds, final SearchQueryRequest query) {
    return mappingRuleRepository.search(SearchQueryRequest.pageOf(query), mappingRuleIds);
  }

  public MappingRuleDto getMappingRule(final String mappingRuleId) {
    return mappingRuleRepository.get(mappingRuleId).orElseThrow(() -> notFound(mappingRuleId));
  }

  public MappingRuleDto createMappingRule(final MappingRuleDto mappingRule) {
    AccessStoreValidation.requireNoViolations(
        validation.validateMappingRule(
            mappingRule.mappingRuleId(),
            mappingRule.claimName(),
            mappingRule.claimValue(),
            mappingRule.name()));
    if (mappingRuleRepository.get(mappingRule.mappingRuleId()).isPresent()) {
      throw alreadyExists(mappingRule.mappingRuleId());
    }
    requireClaimNotMapped(mappingRule.claimName(), mappingRule.claimValue());
    // a grant or membership racing a delete of this id can outlive it; a new mapping rule must not
    // inherit it. A create of the same id racing this one passes the check above too, so this can
    // strip what that create already set up; that fails closed, and the insert rejects one of them
    authorizationAdminService.deleteAllOf(
        AuthorizationOwnerType.MAPPING_RULE, mappingRule.mappingRuleId());
    removeMemberships(mappingRule.mappingRuleId());
    // the check above can miss a concurrent create of the same id; the insert cannot
    if (!mappingRuleRepository.insertIfAbsent(mappingRule)) {
      throw alreadyExists(mappingRule.mappingRuleId());
    }
    return mappingRule;
  }

  /**
   * Replaces the claim and name of the mapping rule; its memberships and authorizations are kept.
   */
  public MappingRuleDto updateMappingRule(final MappingRuleDto mappingRule) {
    AccessStoreValidation.requireNoViolations(
        validation.validateMappingRuleUpdate(
            mappingRule.claimName(), mappingRule.claimValue(), mappingRule.name()));
    if (mappingRuleRepository.get(mappingRule.mappingRuleId()).isEmpty()) {
      throw notFound(mappingRule.mappingRuleId());
    }
    // like on create, an update racing another to the same claim can pass this check too
    mappingRuleRepository
        .getByClaim(mappingRule.claimName(), mappingRule.claimValue())
        .filter(other -> !other.mappingRuleId().equals(mappingRule.mappingRuleId()))
        .ifPresent(
            other -> {
              throw claimAlreadyMapped(mappingRule.claimName(), mappingRule.claimValue());
            });
    if (!mappingRuleRepository.update(mappingRule)) {
      throw notFound(mappingRule.mappingRuleId());
    }
    return mappingRule;
  }

  /**
   * Deletes the mapping rule, the authorizations it owns and its role, group and tenant
   * memberships.
   */
  public void deleteMappingRule(final String mappingRuleId) {
    getMappingRule(mappingRuleId);
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.MAPPING_RULE, mappingRuleId);
    removeMemberships(mappingRuleId);
    mappingRuleRepository.delete(mappingRuleId);
  }

  private void requireClaimNotMapped(final String claimName, final String claimValue) {
    if (mappingRuleRepository.getByClaim(claimName, claimValue).isPresent()) {
      throw claimAlreadyMapped(claimName, claimValue);
    }
  }

  private static OptimizeConflictException claimAlreadyMapped(
      final String claimName, final String claimValue) {
    return new OptimizeConflictException(
        "A mapping rule for claim '"
            + claimName
            + "' with value '"
            + claimValue
            + "' already exists");
  }

  private static OptimizeConflictException alreadyExists(final String mappingRuleId) {
    return new OptimizeConflictException("Mapping rule '" + mappingRuleId + "' already exists");
  }

  private void removeMemberships(final String mappingRuleId) {
    roleRepository.removeMemberFromAllRoles(EntityType.MAPPING_RULE, mappingRuleId);
    groupRepository.removeMemberFromAllGroups(EntityType.MAPPING_RULE, mappingRuleId);
    tenantRepository.removeMemberFromAllTenants(EntityType.MAPPING_RULE, mappingRuleId);
  }

  private static NotFoundException notFound(final String mappingRuleId) {
    return new NotFoundException("Mapping rule '" + mappingRuleId + "' does not exist");
  }
}
