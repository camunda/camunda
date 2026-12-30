/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions.seeds;

import static io.camunda.it.auth.requiredpermissions.seeds.IdentitySeeds.createGroup;
import static io.camunda.it.auth.requiredpermissions.seeds.IdentitySeeds.createMappingRule;
import static io.camunda.it.auth.requiredpermissions.seeds.IdentitySeeds.createRole;
import static io.camunda.it.auth.requiredpermissions.seeds.IdentitySeeds.createUser;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.OwnerType;
import io.camunda.client.api.search.enums.PermissionType;
import io.camunda.client.api.search.enums.ResourceType;
import java.util.Map;
import java.util.UUID;

/** Seeds for the tenant, authorization and cluster variable recipes. */
final class TenantSeeds {

  private TenantSeeds() {}

  static Map<String, Seed> seeds() {
    return Map.ofEntries(
        // A tenant ID that is not created yet: create calls take it fresh for each case.
        Map.entry("newTenantId", ctx -> Map.of("id", uniqueId("drift-tenant"))),
        Map.entry("tenant", ctx -> Map.of("id", createTenant(ctx.admin()))),
        Map.entry("tenantUser", ctx -> tenantUser(ctx.admin())),
        Map.entry("tenantClient", ctx -> tenantClient(ctx.admin())),
        Map.entry("tenantGroup", ctx -> tenantGroup(ctx.admin())),
        Map.entry("tenantRole", ctx -> tenantRole(ctx.admin())),
        Map.entry("tenantMappingRule", ctx -> tenantMappingRule(ctx.admin())),
        Map.entry(
            "authorization",
            ctx -> Map.of("key", createAuthorization(ctx.admin(), ctx.adminUsername()))),
        Map.entry("globalVariable", ctx -> Map.of("name", createGlobalVariable(ctx.admin()))),
        Map.entry("tenantVariable", ctx -> tenantVariable(ctx.admin())));
  }

  /** A short unique ID, short enough for tenant IDs (at most 31 characters). */
  private static String uniqueId(final String prefix) {
    return prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
  }

  /** A tenant. */
  private static String createTenant(final CamundaClient admin) {
    final var tenantId = uniqueId("drift-tenant");
    admin.newCreateTenantCommand().tenantId(tenantId).name(tenantId).send().join();
    return tenantId;
  }

  /** A tenant with one user assigned, so that tenant user searches return an item. */
  private static Map<String, String> tenantUser(final CamundaClient admin) {
    final var tenantId = createTenant(admin);
    final var username = createUser(admin);
    admin.newAssignUserToTenantCommand().username(username).tenantId(tenantId).send().join();
    return Map.of("tenantId", tenantId, "username", username);
  }

  /** A tenant with one client assigned. */
  private static Map<String, String> tenantClient(final CamundaClient admin) {
    final var tenantId = createTenant(admin);
    final var clientId = uniqueId("drift-client");
    admin.newAssignClientToTenantCommand().clientId(clientId).tenantId(tenantId).send().join();
    return Map.of("tenantId", tenantId, "clientId", clientId);
  }

  /** A tenant with one group assigned. */
  private static Map<String, String> tenantGroup(final CamundaClient admin) {
    final var tenantId = createTenant(admin);
    final var groupId = createGroup(admin);
    admin.newAssignGroupToTenantCommand().groupId(groupId).tenantId(tenantId).send().join();
    return Map.of("tenantId", tenantId, "groupId", groupId);
  }

  /** A tenant with one role assigned. */
  private static Map<String, String> tenantRole(final CamundaClient admin) {
    final var tenantId = createTenant(admin);
    final var roleId = createRole(admin);
    admin.newAssignRoleToTenantCommand().roleId(roleId).tenantId(tenantId).send().join();
    return Map.of("tenantId", tenantId, "roleId", roleId);
  }

  /** A tenant with one mapping rule assigned. */
  private static Map<String, String> tenantMappingRule(final CamundaClient admin) {
    final var tenantId = createTenant(admin);
    final var mappingRuleId = createMappingRule(admin);
    admin
        .newAssignMappingRuleToTenantCommand()
        .mappingRuleId(mappingRuleId)
        .tenantId(tenantId)
        .send()
        .join();
    return Map.of("tenantId", tenantId, "mappingRuleId", mappingRuleId);
  }

  /** An authorization of the owner on process definitions, returns its key. */
  private static String createAuthorization(final CamundaClient admin, final String ownerId) {
    final var key =
        admin
            .newCreateAuthorizationCommand()
            .ownerId(ownerId)
            .ownerType(OwnerType.USER)
            .resourceId(uniqueId("drift-process"))
            .resourceType(ResourceType.PROCESS_DEFINITION)
            .permissionTypes(PermissionType.READ_PROCESS_DEFINITION)
            .send()
            .join()
            .getAuthorizationKey();
    return String.valueOf(key);
  }

  /** A global cluster variable, returns its name. */
  private static String createGlobalVariable(final CamundaClient admin) {
    final var name = uniqueId("drift-global");
    admin.newGloballyScopedClusterVariableCreateRequest().create(name, "drift").send().join();
    return name;
  }

  /** A tenant cluster variable in a new tenant. */
  private static Map<String, String> tenantVariable(final CamundaClient admin) {
    final var tenantId = createTenant(admin);
    final var name = uniqueId("drift-tenant-var");
    admin.newTenantScopedClusterVariableCreateRequest(tenantId).create(name, "drift").send().join();
    return Map.of("tenantId", tenantId, "name", name);
  }
}
