/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import io.camunda.optimize.dto.optimize.access.GroupDto;
import io.camunda.optimize.service.security.migration.IdentifierMapper.IdKind;
import io.camunda.optimize.service.security.migration.Plan.ParentKind;
import io.camunda.optimize.service.security.migration.mi.Mi;
import io.camunda.security.api.model.authz.EntityType;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The store ids of the users, groups and clients that Management Identity knows. An id is resolved
 * once, so a principal that shows up in several roles and tenants gives one finding at most.
 */
final class PrincipalIds {

  /** How Management Identity answers each claim a user token can be matched by. */
  private static final Map<String, Function<Mi.User, String>> USER_CLAIMS =
      Map.of(
          "sub", Mi.User::id,
          "preferred_username", Mi.User::username,
          "email", Mi.User::email);

  private final MigrationPlanner.Config config;
  private final IdentifierMapper ids;
  private final PlanBuilder plan;
  private final Map<String, List<Mi.User>> usersByGroupId;
  private final Map<String, Optional<String>> userIds = new HashMap<>();
  private final Map<String, Optional<String>> groupIds = new HashMap<>();

  PrincipalIds(
      final MigrationPlanner.Config config,
      final IdentifierMapper ids,
      final PlanBuilder plan,
      final List<Mi.GroupWithRolesAndUsers> groups) {
    this.config = config;
    this.ids = ids;
    this.plan = plan;
    usersByGroupId =
        groups.stream()
            .collect(
                Collectors.groupingBy(
                    group -> group.group().id(),
                    Collectors.flatMapping(group -> group.users().stream(), Collectors.toList())));
  }

  /** The id the user's token principal has in the store, from the configured username claim. */
  Optional<String> user(final Mi.User user) {
    return userIds.computeIfAbsent(user.id(), ignored -> resolveUser(user));
  }

  Optional<String> client(final String clientId) {
    return ids.map(IdKind.CLIENT, config.idPattern(), clientId);
  }

  /**
   * The id of the group, which becomes part of the plan: unless groups come from the token, the
   * store group is created with the users Management Identity has in it.
   */
  Optional<String> includeGroup(final Mi.Group group) {
    return groupIds.computeIfAbsent(group.id(), ignored -> resolveAndPlanGroup(group));
  }

  /** The store id of a group the plan already included, empty for any other group. */
  Optional<String> knownGroup(final Mi.Group group) {
    return groupIds.getOrDefault(group.id(), Optional.empty());
  }

  private Optional<String> resolveUser(final Mi.User user) {
    final String label = user.username() != null ? user.username() : user.id();
    final String claim = config.usernameClaim();
    final Function<Mi.User, String> claimValue = USER_CLAIMS.get(claim);
    if (claimValue == null) {
      plan.warn("User '%s' skipped: MI does not know the claim '%s'.", label, claim);
      return Optional.empty();
    }
    final String value = claimValue.apply(user);
    if (value == null || value.isBlank()) {
      plan.warn("User '%s' skipped: MI has no value for %s.", label, claim);
      return Optional.empty();
    }
    final Optional<String> id = ids.map(IdKind.USER, config.idPattern(), value);
    if (id.isEmpty()) {
      plan.warn("User '%s' skipped: no valid store id for %s.", label, value);
    } else if (!id.get().equals(value)) {
      plan.warn(
          "User '%s' migrated as '%s', which will not match the %s claim value '%s'.",
          label, id.get(), claim, value);
    }
    return id;
  }

  private Optional<String> resolveAndPlanGroup(final Mi.Group group) {
    final Optional<String> id = ids.map(IdKind.GROUP, config.groupIdPattern(), group.name());
    if (id.isEmpty()) {
      plan.warn("Group '%s' has no valid store id, skipped.", group.name());
    } else if (!config.groupsClaimConfigured()) {
      planGroup(id.get(), group);
    }
    return id;
  }

  private void planGroup(final String groupId, final Mi.Group group) {
    plan.group(new GroupDto(groupId, group.name(), null));
    usersByGroupId
        .getOrDefault(group.id(), List.of())
        .forEach(
            user ->
                user(user)
                    .ifPresent(
                        userId -> plan.member(ParentKind.GROUP, groupId, EntityType.USER, userId)));
  }
}
