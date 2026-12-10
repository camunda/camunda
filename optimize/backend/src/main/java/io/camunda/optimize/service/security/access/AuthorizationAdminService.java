/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_ADMIN_COMPONENT;
import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_COMPONENT;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.rest.exceptions.NotFoundException;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Grants and revokes ACCESS on the {@code optimize} and {@code optimize-admin} components. Only
 * exists while the store decides access. Who may call it is decided by the caller.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class AuthorizationAdminService {

  /** {@code *} is every component, which the initialization config can grant. */
  private static final Set<String> COMPONENTS =
      Set.of(OPTIMIZE_COMPONENT, OPTIMIZE_ADMIN_COMPONENT, "*");

  private static final Set<AuthorizationOwnerType> OWNER_TYPES =
      Set.of(
          AuthorizationOwnerType.USER,
          AuthorizationOwnerType.CLIENT,
          AuthorizationOwnerType.GROUP,
          AuthorizationOwnerType.ROLE,
          AuthorizationOwnerType.MAPPING_RULE);

  private final AuthorizationRepository authorizationRepository;
  private final RoleRepository roleRepository;
  private final GroupRepository groupRepository;
  private final MappingRuleRepository mappingRuleRepository;
  private final OptimizeAdminHolders adminHolders;
  private final CamundaSecurityLibraryProperties securityProperties;
  private final AccessStoreValidation validation;

  public AuthorizationAdminService(
      final AuthorizationRepository authorizationRepository,
      final RoleRepository roleRepository,
      final GroupRepository groupRepository,
      final MappingRuleRepository mappingRuleRepository,
      final OptimizeAdminHolders adminHolders,
      final CamundaSecurityLibraryProperties securityProperties,
      final AccessStoreValidation validation) {
    this.authorizationRepository = authorizationRepository;
    this.roleRepository = roleRepository;
    this.groupRepository = groupRepository;
    this.mappingRuleRepository = mappingRuleRepository;
    this.adminHolders = adminHolders;
    this.securityProperties = securityProperties;
    this.validation = validation;
  }

  /** The authorizations matching every given filter; see {@link AuthorizationRepository#search}. */
  public List<AuthorizationDto> search(
      final AuthorizationOwnerType ownerType,
      final String ownerId,
      final Collection<String> resourceIds) {
    return authorizationRepository.search(ownerType, ownerId, resourceIds);
  }

  /**
   * Grants ACCESS on the component to the owner; granting twice is a no-op. Returns the grant,
   * whose id is what {@link #revoke(String)} takes.
   */
  public AuthorizationDto grant(
      final AuthorizationOwnerType ownerType, final String ownerId, final String component) {
    validate(ownerType, ownerId, component);
    requireOwnerExists(ownerType, ownerId);
    final AuthorizationDto grant =
        CslAccessStoreInitializer.initializedAuthorization(
            ownerType,
            ownerId,
            AuthorizationResourceType.COMPONENT,
            component,
            Set.of(PermissionType.ACCESS));
    authorizationRepository.upsert(grant);
    return grant;
  }

  /**
   * Revokes the grant with this id; a no-op when there is none. Rejected when it belongs to the
   * {@code admin} role.
   */
  public void revoke(final String authorizationId) {
    authorizationRepository
        .get(authorizationId)
        .ifPresent(
            grant -> {
              adminHolders.requireNotGrantOfAdminRole(grant);
              authorizationRepository.delete(grant.id());
            });
  }

  /** Deletes every authorization the owner holds, for when the owner itself is deleted. */
  public void deleteAllOf(final AuthorizationOwnerType ownerType, final String ownerId) {
    authorizationRepository.deleteByOwner(ownerType, ownerId);
  }

  private void validate(
      final AuthorizationOwnerType ownerType, final String ownerId, final String component) {
    if (ownerType == null || !OWNER_TYPES.contains(ownerType)) {
      throw new BadRequestException("Owner type must be one of " + OWNER_TYPES);
    }
    if (component == null || !COMPONENTS.contains(component)) {
      throw new BadRequestException("Component must be one of " + COMPONENTS);
    }
    AccessStoreValidation.requireNoViolations(
        validation.validateAuthorization(
            ownerId,
            ownerType,
            AuthorizationResourceType.COMPONENT,
            component,
            null,
            Set.of(PermissionType.ACCESS)));
  }

  private void requireOwnerExists(final AuthorizationOwnerType ownerType, final String ownerId) {
    final boolean exists =
        switch (ownerType) {
          case ROLE -> roleRepository.get(ownerId).isPresent();
          // with a groups claim, groups come from the token and are not stored
          case GROUP ->
              securityProperties.getAuthentication().getOidc().isGroupsClaimConfigured()
                  || groupRepository.get(ownerId).isPresent();
          case MAPPING_RULE -> mappingRuleRepository.get(ownerId).isPresent();
          // users and clients live in the identity provider, not in the store
          default -> true;
        };
    if (!exists) {
      throw new NotFoundException(ownerType + " '" + ownerId + "' does not exist");
    }
  }
}
