/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import io.camunda.security.validation.AuthorizationValidator;
import io.camunda.security.validation.GroupValidator;
import io.camunda.security.validation.IdentifierValidator;
import io.camunda.security.validation.RoleValidator;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Checks what Optimize writes to its access store with the security library's validators, so it
 * accepts the same ids as the Orchestration Cluster. Returns the violations rather than throwing,
 * so each caller reports them its own way; the admin API rejects them with {@link
 * #requireNoViolations}.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class AccessStoreValidation {

  private final RoleValidator roleValidator;
  private final GroupValidator groupValidator;
  private final AuthorizationValidator authorizationValidator;

  public AccessStoreValidation(final CamundaSecurityLibraryProperties securityProperties) {
    final IdentifierValidator identifierValidator =
        new IdentifierValidator(
            securityProperties.getCompiledIdValidationPattern(),
            securityProperties.getCompiledGroupIdValidationPattern());
    roleValidator = new RoleValidator(identifierValidator);
    groupValidator = new GroupValidator(identifierValidator);
    authorizationValidator = new AuthorizationValidator(identifierValidator);
  }

  public List<String> validateRole(final String roleId, final String name) {
    return roleValidator.validate(roleId, name);
  }

  public List<String> validateGroup(final String groupId, final String name) {
    return groupValidator.validate(groupId, name);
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

  /** Rejects a request with these violations as a bad request; a no-op when there are none. */
  public static void requireNoViolations(final List<String> violations) {
    if (!violations.isEmpty()) {
      throw new BadRequestException(String.join("; ", violations));
    }
  }
}
