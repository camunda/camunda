/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest;

import io.camunda.security.api.model.authz.EntityType;
import java.util.Map;

/**
 * Member type segments of the access admin API {@code /groups/{groupId}/users/{username}}, {@code
 * /tenants/{tenantId}/mapping-rules/{mappingRuleId}}.
 */
final class AdminMemberPaths {

  private static final Map<String, EntityType> MEMBER_TYPES =
      Map.of(
          "users", EntityType.USER,
          "clients", EntityType.CLIENT,
          "groups", EntityType.GROUP,
          "roles", EntityType.ROLE,
          "mapping-rules", EntityType.MAPPING_RULE);

  private AdminMemberPaths() {}

  /** The member type of a segment that the controller's path pattern already restricted. */
  static EntityType memberType(final String segment) {
    return MEMBER_TYPES.get(segment);
  }
}
