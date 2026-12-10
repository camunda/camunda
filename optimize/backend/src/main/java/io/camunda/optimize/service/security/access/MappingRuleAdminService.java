/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.dto.optimize.access.GroupMemberDto;
import io.camunda.optimize.dto.optimize.access.MappingRuleDto;
import io.camunda.optimize.dto.optimize.access.RoleMemberDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.exceptions.conflict.OptimizeConflictException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.EntityType;
import java.util.List;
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
  private final AuthorizationAdminService authorizationAdminService;
  private final OptimizeAdminHolders adminHolders;
  private final AccessAdminValidation validation;

  public MappingRuleAdminService(
      final MappingRuleRepository mappingRuleRepository,
      final RoleRepository roleRepository,
      final GroupRepository groupRepository,
      final AuthorizationAdminService authorizationAdminService,
      final OptimizeAdminHolders adminHolders,
      final AccessAdminValidation validation) {
    this.mappingRuleRepository = mappingRuleRepository;
    this.validation = validation;
    this.roleRepository = roleRepository;
    this.groupRepository = groupRepository;
    this.authorizationAdminService = authorizationAdminService;
    this.adminHolders = adminHolders;
  }

  public List<MappingRuleDto> getMappingRules() {
    return mappingRuleRepository.getAll();
  }

  public MappingRuleDto getMappingRule(final String mappingRuleId) {
    return mappingRuleRepository
        .get(mappingRuleId)
        .orElseThrow(
            () -> new NotFoundException("Mapping rule '" + mappingRuleId + "' does not exist"));
  }

  public MappingRuleDto createMappingRule(final MappingRuleDto mappingRule) {
    validation.requireValidId(mappingRule.mappingRuleId(), "mappingRuleId");
    requireNotBlank(mappingRule.claimName(), "claimName");
    requireNotBlank(mappingRule.claimValue(), "claimValue");
    if (mappingRuleRepository.get(mappingRule.mappingRuleId()).isPresent()) {
      throw new OptimizeConflictException(
          "Mapping rule '" + mappingRule.mappingRuleId() + "' already exists");
    }
    if (mappingRuleRepository
        .getByClaim(mappingRule.claimName(), mappingRule.claimValue())
        .isPresent()) {
      throw new OptimizeConflictException(
          "A mapping rule for claim '"
              + mappingRule.claimName()
              + "' with value '"
              + mappingRule.claimValue()
              + "' already exists");
    }
    authorizationAdminService.deleteAllOf(
        AuthorizationOwnerType.MAPPING_RULE, mappingRule.mappingRuleId());
    removeMemberships(mappingRule.mappingRuleId());
    if (!mappingRuleRepository.insertIfAbsent(mappingRule)) {
      throw new OptimizeConflictException(
          "Mapping rule '" + mappingRule.mappingRuleId() + "' already exists");
    }
    return mappingRule;
  }

  /**
   * Deletes the mapping rule, the authorizations it owns and its role and group memberships.
   * Rejected when it is the last way to an {@code optimize-admin} holder.
   */
  public void deleteMappingRule(final String mappingRuleId) {
    getMappingRule(mappingRuleId);
    adminHolders.requireOtherHolderWhenDeleting(EntityType.MAPPING_RULE, mappingRuleId);
    authorizationAdminService.deleteAllOf(AuthorizationOwnerType.MAPPING_RULE, mappingRuleId);
    removeMemberships(mappingRuleId);
    mappingRuleRepository.delete(mappingRuleId);
  }

  private void removeMemberships(final String mappingRuleId) {
    roleRepository
        .getRoleIdsOfMembers(EntityType.MAPPING_RULE, List.of(mappingRuleId))
        .forEach(
            roleId ->
                roleRepository.removeMember(
                    roleId, new RoleMemberDto(EntityType.MAPPING_RULE, mappingRuleId)));
    groupRepository
        .getGroupIdsOfMembers(EntityType.MAPPING_RULE, List.of(mappingRuleId))
        .forEach(
            groupId ->
                groupRepository.removeMember(
                    groupId, new GroupMemberDto(EntityType.MAPPING_RULE, mappingRuleId)));
  }

  private static void requireNotBlank(final String value, final String field) {
    if (value == null || value.isBlank()) {
      throw new BadRequestException("'" + field + "' must not be blank");
    }
  }
}
