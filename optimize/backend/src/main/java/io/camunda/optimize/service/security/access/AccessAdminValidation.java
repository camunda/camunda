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
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import io.camunda.security.validation.IdentifierValidator;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Request checks shared by the access admin services. Ids are checked with the security library's
 * {@link IdentifierValidator}, as the Orchestration Cluster does for the same ids.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class AccessAdminValidation {

  private final IdentifierValidator validator;

  public AccessAdminValidation(final CamundaSecurityLibraryProperties securityProperties) {
    validator =
        new IdentifierValidator(
            securityProperties.getCompiledIdValidationPattern(),
            securityProperties.getCompiledGroupIdValidationPattern());
  }

  /**
   * Checks the id of a role, group or mapping rule that the admin API creates, with the same rule
   * as the Orchestration Cluster: the pattern of {@code camunda.security.id-validation-pattern} and
   * its length limit. The ids are used as path segments, so a character the pattern rejects, such
   * as a slash, would leave the entity out of reach of the other endpoints.
   */
  public void requireValidId(final String id, final String field) {
    final var violations = new ArrayList<String>();
    validator.validateId(id, field, violations);
    reject(violations);
  }

  /** A group owner is checked with the group pattern, which allows ids from a groups claim. */
  public void requireOwnerId(final AuthorizationOwnerType ownerType, final String ownerId) {
    final var violations = new ArrayList<String>();
    if (ownerType == AuthorizationOwnerType.GROUP) {
      validator.validateGroupId(ownerId, "ownerId", violations);
    } else {
      validator.validateId(ownerId, "ownerId", violations);
    }
    reject(violations);
  }

  public void requireMember(
      final EntityType type, final String memberId, final Set<EntityType> allowed) {
    if (type == null || !allowed.contains(type)) {
      throw new BadRequestException("Member type must be one of " + allowed);
    }
    final var violations = new ArrayList<String>();
    validator.validateMemberId(memberId, type, violations);
    reject(violations);
  }

  private static void reject(final List<String> violations) {
    if (!violations.isEmpty()) {
      throw new BadRequestException(String.join("; ", violations));
    }
  }
}
