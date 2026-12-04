/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.optimize.rest.exceptions.BadRequestException;
import io.camunda.security.api.model.authz.EntityType;
import java.util.Set;

/** Request checks shared by the access admin services. */
final class AccessAdminValidation {

  private AccessAdminValidation() {}

  static void requireId(final String value, final String field) {
    if (value == null || value.isBlank()) {
      throw new BadRequestException("'" + field + "' must not be blank");
    }
  }

  static void requireMember(
      final EntityType type, final String memberId, final Set<EntityType> allowed) {
    if (!allowed.contains(type)) {
      throw new BadRequestException("Member type must be one of " + allowed);
    }
    requireId(memberId, "memberId");
  }
}
