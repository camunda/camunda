/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions.seeds;

import io.camunda.client.CamundaClient;
import io.camunda.it.util.TestHelper;
import java.util.Map;
import java.util.UUID;

/**
 * Seeds for the identity recipes: the admin, roles, users, groups, mapping rules, and their role
 * and group memberships.
 */
final class IdentitySeeds {

  private IdentitySeeds() {}

  static Map<String, Seed> seeds() {
    return Map.ofEntries(
        Map.entry("admin", ctx -> Map.of("username", ctx.adminUsername())),
        Map.entry("role", ctx -> Map.of("id", createRole(ctx.admin()))),
        Map.entry("group", ctx -> Map.of("id", createGroup(ctx.admin()))),
        Map.entry("user", ctx -> Map.of("username", createUser(ctx.admin()))),
        Map.entry("mappingRule", ctx -> Map.of("id", createMappingRule(ctx.admin()))),
        Map.entry("groupUser", ctx -> createGroupUser(ctx.admin())),
        Map.entry("groupClient", ctx -> createGroupClient(ctx.admin())),
        Map.entry("groupMappingRule", ctx -> createGroupMappingRule(ctx.admin())),
        Map.entry("roleUser", ctx -> createRoleUser(ctx.admin())),
        Map.entry("roleClient", ctx -> createRoleClient(ctx.admin())),
        Map.entry("roleGroup", ctx -> createRoleGroup(ctx.admin())),
        Map.entry("roleMappingRule", ctx -> createRoleMappingRule(ctx.admin())));
  }

  /** A role with no members. */
  static String createRole(final CamundaClient admin) {
    final var roleId = "drift-role-" + UUID.randomUUID();
    admin.newCreateRoleCommand().roleId(roleId).name(roleId).send().join();
    return roleId;
  }

  /** A group with no members. */
  static String createGroup(final CamundaClient admin) {
    final var groupId = "drift-group-" + UUID.randomUUID();
    admin.newCreateGroupCommand().groupId(groupId).name(groupId).send().join();
    return groupId;
  }

  /** A user with no roles, groups or tenants. */
  static String createUser(final CamundaClient admin) {
    final var username = "drift-user-" + UUID.randomUUID();
    admin
        .newCreateUserCommand()
        .username(username)
        .name(username)
        .password("password")
        .send()
        .join();
    return username;
  }

  /** A mapping rule that no one is assigned to. */
  static String createMappingRule(final CamundaClient admin) {
    final var mappingRuleId = "drift-mapping-rule-" + UUID.randomUUID();
    admin
        .newCreateMappingRuleCommand()
        .mappingRuleId(mappingRuleId)
        .name(mappingRuleId)
        .claimName("drift-claim")
        .claimValue(mappingRuleId)
        .send()
        .join();
    return mappingRuleId;
  }

  /** A group with one user in it. Search and unassign calls both need a member to act on. */
  private static Map<String, String> createGroupUser(final CamundaClient admin) {
    final var groupId = createGroup(admin);
    final var username = createUser(admin);
    admin.newAssignUserToGroupCommand().username(username).groupId(groupId).send().join();
    TestHelper.waitForUserGroupAssignment(admin, groupId, username);
    return Map.of("groupId", groupId, "username", username);
  }

  /** A group with one client in it. */
  private static Map<String, String> createGroupClient(final CamundaClient admin) {
    final var groupId = createGroup(admin);
    final var clientId = "drift-client-" + UUID.randomUUID();
    admin.newAssignClientToGroupCommand().clientId(clientId).groupId(groupId).send().join();
    return Map.of("groupId", groupId, "clientId", clientId);
  }

  /** A group with one mapping rule assigned to it. */
  private static Map<String, String> createGroupMappingRule(final CamundaClient admin) {
    final var groupId = createGroup(admin);
    final var mappingRuleId = createMappingRule(admin);
    admin
        .newAssignMappingRuleToGroupCommand()
        .mappingRuleId(mappingRuleId)
        .groupId(groupId)
        .send()
        .join();
    return Map.of("groupId", groupId, "mappingRuleId", mappingRuleId);
  }

  /** A role with one user assigned to it. */
  private static Map<String, String> createRoleUser(final CamundaClient admin) {
    final var roleId = createRole(admin);
    final var username = createUser(admin);
    admin.newAssignRoleToUserCommand().roleId(roleId).username(username).send().join();
    TestHelper.waitForUserRoleAssignment(admin, roleId, username);
    return Map.of("roleId", roleId, "username", username);
  }

  /** A role with one client assigned to it. */
  private static Map<String, String> createRoleClient(final CamundaClient admin) {
    final var roleId = createRole(admin);
    final var clientId = "drift-client-" + UUID.randomUUID();
    admin.newAssignRoleToClientCommand().roleId(roleId).clientId(clientId).send().join();
    return Map.of("roleId", roleId, "clientId", clientId);
  }

  /** A role with one group assigned to it. */
  private static Map<String, String> createRoleGroup(final CamundaClient admin) {
    final var roleId = createRole(admin);
    final var groupId = createGroup(admin);
    admin.newAssignRoleToGroupCommand().roleId(roleId).groupId(groupId).send().join();
    return Map.of("roleId", roleId, "groupId", groupId);
  }

  /** A role with one mapping rule assigned to it. */
  private static Map<String, String> createRoleMappingRule(final CamundaClient admin) {
    final var roleId = createRole(admin);
    final var mappingRuleId = createMappingRule(admin);
    admin
        .newAssignRoleToMappingRuleCommand()
        .roleId(roleId)
        .mappingRuleId(mappingRuleId)
        .send()
        .join();
    return Map.of("roleId", roleId, "mappingRuleId", mappingRuleId);
  }
}
