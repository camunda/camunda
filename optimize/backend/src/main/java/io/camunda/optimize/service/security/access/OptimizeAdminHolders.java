/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.ADMIN_ROLE_ID;
import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_ADMIN_COMPONENT;
import static io.camunda.optimize.service.security.access.CslAccessStoreInitializer.OPTIMIZE_COMPONENT;

import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Checks that some user, group, role or mapping rule holds both {@code optimize} and {@code
 * optimize-admin}, because otherwise nobody could use the admin API to grant access any more. It is
 * checked at startup. Prevents the deletion of the admin role and its grants.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class OptimizeAdminHolders {

  private static final String WILDCARD = "*";

  private final AuthorizationRepository authorizationRepository;
  private final RoleRepository roleRepository;
  private final GroupRepository groupRepository;
  private final MappingRuleRepository mappingRuleRepository;
  private final CamundaSecurityLibraryProperties securityProperties;

  public OptimizeAdminHolders(
      final AuthorizationRepository authorizationRepository,
      final RoleRepository roleRepository,
      final GroupRepository groupRepository,
      final MappingRuleRepository mappingRuleRepository,
      final CamundaSecurityLibraryProperties securityProperties) {
    this.authorizationRepository = authorizationRepository;
    this.roleRepository = roleRepository;
    this.groupRepository = groupRepository;
    this.mappingRuleRepository = mappingRuleRepository;
    this.securityProperties = securityProperties;
  }

  /**
   * Whether some owner of an {@code optimize-admin} grant also holds {@code optimize} and reaches
   * somebody. A grant on {@code *} counts for both components.
   */
  boolean existAtLeastOneAdmin() {
    return authorizationRepository
        .getByResourceIds(
            AuthorizationResourceType.COMPONENT,
            List.of(OPTIMIZE_ADMIN_COMPONENT, WILDCARD),
            PermissionType.ACCESS)
        .stream()
        .filter(admin -> hasHolder(admin.ownerType(), admin.ownerId()))
        .anyMatch(this::alsoHoldsOptimize);
  }

  private boolean alsoHoldsOptimize(final AuthorizationDto admin) {
    // a client needs no optimize grant until Authorization is enforced for clients
    return WILDCARD.equals(admin.resourceId())
        || admin.ownerType() == AuthorizationOwnerType.CLIENT
        || !authorizationRepository
            .getByOwnersAndResourceIds(
                AuthorizationResourceType.COMPONENT,
                Map.of(admin.ownerType(), Set.of(admin.ownerId())),
                List.of(OPTIMIZE_COMPONENT),
                PermissionType.ACCESS)
            .isEmpty();
  }

  public void requireNotAdminRole(final String roleId) {
    if (ADMIN_ROLE_ID.equals(roleId)) {
      throw new BadRequestException(
          String.format("Role [%s] is the admin role and cannot be deleted.", roleId));
    }
  }

  public void requireNotGrantOfAdminRole(final AuthorizationDto grant) {
    if (grant.ownerType() == AuthorizationOwnerType.ROLE && ADMIN_ROLE_ID.equals(grant.ownerId())) {
      throw new BadRequestException(
          String.format(
              "Authorization [%s] belongs to the admin role [%s] and cannot be deleted.",
              grant.id(), grant.ownerId()));
    }
  }

  /**
   * Whether the owner reaches somebody: a user or client always, a mapping rule if it exists, and a
   * role or stored group if it exists and has a member.
   */
  private boolean hasHolder(final AuthorizationOwnerType ownerType, final String id) {
    return switch (ownerType) {
      case USER, CLIENT -> true;
      case MAPPING_RULE -> mappingRuleRepository.get(id).isPresent();
      // with a groups claim, group members live in the identity provider and cannot be checked
      case GROUP ->
          securityProperties.getAuthentication().getOidc().isGroupsClaimConfigured()
              || !groupRepository.getMembersIfExists(id).isEmpty();
      case ROLE -> !roleRepository.getMembersIfExists(id).isEmpty();
      default -> false;
    };
  }
}
