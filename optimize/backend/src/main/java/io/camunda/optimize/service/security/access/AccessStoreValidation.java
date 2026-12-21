/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static io.camunda.optimize.service.db.DatabaseConstants.MAX_RESPONSE_SIZE_LIMIT;

import io.camunda.optimize.dto.optimize.rest.pagination.PaginationRequestDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import io.camunda.security.validation.AuthorizationValidator;
import io.camunda.security.validation.GroupValidator;
import io.camunda.security.validation.IdentifierValidator;
import io.camunda.security.validation.MappingRuleValidator;
import io.camunda.security.validation.RoleValidator;
import io.camunda.security.validation.TenantValidator;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Checks what Optimize writes to its access store with the security library's validators, so it
 * accepts the same ids as the Orchestration Cluster. Returns the violations rather than throwing,
 * so each caller reports them its own way; the admin API rejects them with {@link
 * #requireNoViolations}. Also checks that what an admin request refers to exists in the store.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class AccessStoreValidation {

  public static final int DEFAULT_PAGE_OFFSET = 0;
  public static final int DEFAULT_PAGE_LIMIT = 100;

  private final RoleValidator roleValidator;
  private final GroupValidator groupValidator;
  private final TenantValidator tenantValidator;
  private final AuthorizationValidator authorizationValidator;
  private final MappingRuleValidator mappingRuleValidator;
  private final CamundaSecurityLibraryProperties securityProperties;
  private final RoleRepository roleRepository;
  private final GroupRepository groupRepository;
  private final MappingRuleRepository mappingRuleRepository;

  public AccessStoreValidation(
      final CamundaSecurityLibraryProperties securityProperties,
      final RoleRepository roleRepository,
      final GroupRepository groupRepository,
      final MappingRuleRepository mappingRuleRepository) {
    this.securityProperties = securityProperties;
    this.roleRepository = roleRepository;
    this.groupRepository = groupRepository;
    this.mappingRuleRepository = mappingRuleRepository;
    final IdentifierValidator identifierValidator =
        new IdentifierValidator(
            securityProperties.getCompiledIdValidationPattern(),
            securityProperties.getCompiledGroupIdValidationPattern());
    roleValidator = new RoleValidator(identifierValidator);
    groupValidator = new GroupValidator(identifierValidator);
    tenantValidator = new TenantValidator(identifierValidator);
    authorizationValidator = new AuthorizationValidator(identifierValidator);
    mappingRuleValidator = new MappingRuleValidator(identifierValidator);
  }

  public List<String> validateRole(final String roleId, final String name) {
    return roleValidator.validate(roleId, name);
  }

  public List<String> validateGroup(final String groupId, final String name) {
    return groupValidator.validate(groupId, name);
  }

  public List<String> validateMappingRule(
      final String mappingRuleId,
      final String claimName,
      final String claimValue,
      final String name) {
    return mappingRuleValidator.validateCreateRequest(mappingRuleId, claimName, claimValue, name);
  }

  public List<String> validateMappingRuleUpdate(
      final String claimName, final String claimValue, final String name) {
    return mappingRuleValidator.validateUpdateRequest(claimName, claimValue, name);
  }

  public List<String> validateTenant(final String tenantId, final String name) {
    return tenantValidator.validateCreate(tenantId, name);
  }

  public List<String> validateTenantUpdate(final String name) {
    return tenantValidator.validateUpdate(name);
  }

  public List<String> validateMembers(
      final Collection<String> memberIds, final EntityType memberType) {
    return memberIds == null
        ? List.of()
        : roleValidator.validateMembers(List.copyOf(memberIds), memberType);
  }

  public List<String> validateAuthorization(
      final String ownerId,
      final AuthorizationOwnerType ownerType,
      final AuthorizationResourceType resourceType,
      final String resourceId,
      final String resourcePropertyName,
      final Set<PermissionType> permissions) {
    return authorizationValidator.validate(
        ownerId, ownerType, resourceType, resourceId, resourcePropertyName, permissions);
  }

  /**
   * Rejects an owner that is not in the store as not found. Users and clients live in the identity
   * provider, so they are not checked.
   */
  public void requireOwnerExists(final AuthorizationOwnerType ownerType, final String ownerId) {
    final boolean exists =
        switch (ownerType) {
          case ROLE -> roleRepository.get(ownerId).isPresent();
          case GROUP -> groupExists(ownerId);
          case MAPPING_RULE -> mappingRuleRepository.get(ownerId).isPresent();
          default -> true;
        };
    if (!exists) {
      throw new NotFoundException(ownerType + " '" + ownerId + "' does not exist");
    }
  }

  /**
   * Rejects a member that is not in the store as not found, as the Orchestration Cluster does when
   * an entity is added to a role, group or tenant. Users and clients live in the identity provider,
   * so they are not checked.
   */
  public void requireMemberExists(final EntityType memberType, final String memberId) {
    final boolean exists =
        switch (memberType) {
          case GROUP -> groupExists(memberId);
          case ROLE -> roleRepository.get(memberId).isPresent();
          case MAPPING_RULE -> mappingRuleRepository.get(memberId).isPresent();
          default -> true;
        };
    if (!exists) {
      throw new NotFoundException(memberType + " '" + memberId + "' does not exist");
    }
  }

  // with a groups claim, groups come from the token and are not stored
  private boolean groupExists(final String groupId) {
    return securityProperties.getAuthentication().getOidc().isGroupsClaimConfigured()
        || groupRepository.get(groupId).isPresent();
  }

  /**
   * The requested offset, or {@link #DEFAULT_PAGE_OFFSET} when the caller sent none or no page.
   * Rejects a page that ends past {@link
   * io.camunda.optimize.service.db.DatabaseConstants#MAX_RESPONSE_SIZE_LIMIT} results, which the
   * database refuses to read.
   */
  public static int offsetOf(final PaginationRequestDto pagination) {
    final int offset =
        Optional.ofNullable(pagination)
            .map(PaginationRequestDto::getOffset)
            .orElse(DEFAULT_PAGE_OFFSET);
    if ((long) offset + limitOf(pagination) > MAX_RESPONSE_SIZE_LIMIT) {
      throw new BadRequestException(
          "offset + limit must not exceed " + MAX_RESPONSE_SIZE_LIMIT + " results");
    }
    return offset;
  }

  /** The requested limit, or {@link #DEFAULT_PAGE_LIMIT} when the caller sent none or no page. */
  public static int limitOf(final PaginationRequestDto pagination) {
    return Optional.ofNullable(pagination)
        .map(PaginationRequestDto::getLimit)
        .orElse(DEFAULT_PAGE_LIMIT);
  }

  /** Rejects a request with these violations as a bad request; a no-op when there are none. */
  public static void requireNoViolations(final List<String> violations) {
    if (!violations.isEmpty()) {
      throw new BadRequestException(String.join("; ", violations));
    }
  }
}
