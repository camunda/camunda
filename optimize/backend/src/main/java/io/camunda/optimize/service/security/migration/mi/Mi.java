/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration.mi;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Set;

/**
 * Management Identity's REST shapes, as the 8.8 Identity Migration App reads them. Unknown fields
 * are ignored so a newer Management Identity does not break the read.
 */
public final class Mi {

  private Mi() {}

  /** Which Management Identity setup was read; decides which data the snapshot has. */
  public enum Mode {
    /** Keycloak owns users, groups and clients; Management Identity can list them. */
    KEYCLOAK,
    /** External IdP: Management Identity only has roles, mapping rules and tenants. */
    OIDC
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Permission(String definition, String resourceServerAudience) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Role(String name, String description) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record User(String id, String username, String name, String email) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Group(String id, String name) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Client(String id, String clientId) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record Tenant(String tenantId, String name) {}

  /** {@code operator} is EQUALS or CONTAINS, {@code type} is ROLE or TENANT. */
  @JsonIgnoreProperties(ignoreUnknown = true)
  public record MappingRule(
      String name,
      String claimName,
      String claimValue,
      String operator,
      String type,
      Set<Role> appliedRoles,
      Set<Tenant> appliedTenants) {}

  public record RoleWithPermissions(Role role, List<Permission> permissions) {}

  public record UserWithRoles(User user, List<Role> roles) {}

  public record GroupWithRolesAndUsers(Group group, List<Role> roles, List<User> users) {}

  public record ClientWithPermissions(Client client, List<Permission> permissions) {}

  /** Tenant members; applications are referenced by client id string. */
  public record TenantWithMembers(
      Tenant tenant, List<User> users, List<Group> groups, List<Client> applications) {}

  /** Everything read from Management Identity in one run. Empty lists where a mode has none. */
  public record Snapshot(
      Mode mode,
      List<RoleWithPermissions> roles,
      List<UserWithRoles> users,
      List<GroupWithRolesAndUsers> groups,
      List<ClientWithPermissions> clients,
      List<MappingRule> mappingRules,
      List<TenantWithMembers> tenants) {}
}
