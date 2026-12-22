/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.dto.optimize.access;

import io.camunda.security.api.model.authz.EntityType;

/**
 * An item of a member search of a group, role or tenant. The path names the member type, so an item
 * only carries the member's id, under the name of that type as in the Orchestration Cluster API:
 * {@code {"username": "alice"}}, {@code {"clientId": "billing"}}.
 */
public sealed interface MemberSearchResult {

  static MemberSearchResult of(final EntityType memberType, final String memberId) {
    return switch (memberType) {
      case USER -> new User(memberId);
      case CLIENT -> new Client(memberId);
      case GROUP -> new Group(memberId);
      case ROLE -> new Role(memberId);
      case MAPPING_RULE -> new MappingRule(memberId);
      default -> throw new IllegalArgumentException("Not a member type: " + memberType);
    };
  }

  record User(String username) implements MemberSearchResult {}

  record Client(String clientId) implements MemberSearchResult {}

  record Group(String groupId) implements MemberSearchResult {}

  record Role(String roleId) implements MemberSearchResult {}

  record MappingRule(String mappingRuleId) implements MemberSearchResult {}
}
