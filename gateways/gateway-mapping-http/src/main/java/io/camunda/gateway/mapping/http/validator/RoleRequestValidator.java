/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mapping.http.validator;

import static io.camunda.gateway.mapping.http.validator.RequestValidator.validate;

import io.camunda.gateway.protocol.model.RoleCreateRequest;
import io.camunda.gateway.protocol.model.RoleUpdateRequest;
import io.camunda.security.api.model.authz.EntityType;
import io.camunda.security.validation.IdentifierValidator;
import io.camunda.security.validation.RoleValidator;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.http.ProblemDetail;

public final class RoleRequestValidator {

  private final RoleValidator roleValidator;
  private final IdentifierValidator identifierValidator;

  public RoleRequestValidator(
      final RoleValidator roleValidator, final IdentifierValidator identifierValidator) {
    this.roleValidator = roleValidator;
    this.identifierValidator = identifierValidator;
  }

  public Optional<ProblemDetail> validateCreateRequest(final RoleCreateRequest request) {
    return validate(() -> roleValidator.validate(request.getRoleId(), request.getName()));
  }

  public Optional<ProblemDetail> validateUpdateRequest(
      final String roleId, final RoleUpdateRequest request) {
    return validate(() -> roleValidator.validate(roleId, request.getName()));
  }

  public Optional<ProblemDetail> validateRoleId(final String roleId) {
    return validate(
        () -> {
          final List<String> violations = new ArrayList<>();
          identifierValidator.validateId(roleId, "roleId", violations);
          return violations;
        });
  }

  public Optional<ProblemDetail> validateMemberRequest(
      final String roleId, final String memberId, final EntityType memberType) {
    return validate(() -> roleValidator.validateMember(roleId, memberId, memberType));
  }
}
