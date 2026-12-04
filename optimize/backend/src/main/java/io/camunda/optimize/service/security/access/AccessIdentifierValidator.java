/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import io.camunda.security.validation.IdentifierValidator;
import java.util.ArrayList;
import org.springframework.context.annotation.Conditional;
import org.springframework.stereotype.Component;

/**
 * Checks the id of a role, group or mapping rule that the admin API creates, with the same rule as
 * the Orchestration Cluster: the pattern of {@code camunda.security.id-validation-pattern} and its
 * length limit. The ids are used as path segments, so a character the pattern rejects, such as a
 * slash, would leave the entity out of reach of the other endpoints.
 */
@Component
@Conditional(CslAccessStoreCondition.class)
public class AccessIdentifierValidator {

  private final IdentifierValidator validator;

  public AccessIdentifierValidator(final CamundaSecurityLibraryProperties securityProperties) {
    validator =
        new IdentifierValidator(
            securityProperties.getCompiledIdValidationPattern(),
            securityProperties.getCompiledGroupIdValidationPattern());
  }

  public void requireValidId(final String id, final String field) {
    final var violations = new ArrayList<String>();
    validator.validateId(id, field, violations);
    if (!violations.isEmpty()) {
      throw new BadRequestException(String.join("; ", violations));
    }
  }
}
