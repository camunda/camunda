/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import io.camunda.optimize.service.security.migration.mi.Mi.Client;
import io.camunda.optimize.service.security.migration.mi.Mi.ClientWithPermissions;
import io.camunda.optimize.service.security.migration.mi.Mi.Group;
import io.camunda.optimize.service.security.migration.mi.Mi.GroupWithRolesAndUsers;
import io.camunda.optimize.service.security.migration.mi.Mi.Mode;
import io.camunda.optimize.service.security.migration.mi.Mi.Permission;
import io.camunda.optimize.service.security.migration.mi.Mi.Role;
import io.camunda.optimize.service.security.migration.mi.Mi.RoleWithPermissions;
import io.camunda.optimize.service.security.migration.mi.Mi.Snapshot;
import io.camunda.optimize.service.security.migration.mi.Mi.Tenant;
import io.camunda.optimize.service.security.migration.mi.Mi.TenantWithMembers;
import io.camunda.optimize.service.security.migration.mi.Mi.User;
import io.camunda.optimize.service.security.migration.mi.Mi.UserWithRoles;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.List;
import java.util.Set;

/** A small Management Identity (Keycloak) with the cases the migration must get right. */
final class MiFixtures {

  static final String AUDIENCE = "optimize-api";

  static final Role OPTIMIZE = new Role("Optimize", "Optimize users");
  static final Role OPTIMIZE_ADMINS = new Role("Optimize Admins", null);
  static final Role OPERATE = new Role("Operate", null);

  static final User ALICE = new User("u-alice", "alice", "Alice", "alice@corp.io");
  static final User BOB = new User("u-bob", "bob", "Bob", "bob@corp.io");
  static final User CAROL = new User("u-carol", "carol", "Carol", "carol@corp.io");
  static final User ERIN = new User("u-erin", "erin", "Erin", null);

  static final Group ANALYSTS = new Group("g-analysts", "analysts");

  private MiFixtures() {}

  static MigrationPlanner.Config config(final String usernameClaim, final String clientIdClaim) {
    final var properties = new CamundaSecurityLibraryProperties();
    return new MigrationPlanner.Config(
        AUDIENCE,
        usernameClaim,
        clientIdClaim,
        false,
        false,
        properties.getCompiledIdValidationPattern(),
        properties.getCompiledGroupIdValidationPattern(),
        Set.of("Optimize Admins"),
        false,
        SeededAccess.none());
  }

  static Permission writeAll(final String audience) {
    return new Permission("write:*", audience);
  }

  static Snapshot snapshot() {
    return new Snapshot(
        Mode.KEYCLOAK,
        List.of(
            new RoleWithPermissions(OPTIMIZE, List.of(writeAll(AUDIENCE))),
            new RoleWithPermissions(OPTIMIZE_ADMINS, List.of(writeAll(AUDIENCE))),
            new RoleWithPermissions(OPERATE, List.of(writeAll("operate-api")))),
        List.of(
            new UserWithRoles(ALICE, List.of(OPTIMIZE)),
            new UserWithRoles(BOB, List.of(OPERATE)),
            new UserWithRoles(CAROL, List.of(OPTIMIZE_ADMINS)),
            new UserWithRoles(ERIN, List.of())),
        List.of(new GroupWithRolesAndUsers(ANALYSTS, List.of(OPTIMIZE), List.of(ERIN))),
        List.of(
            new ClientWithPermissions(new Client("c-1", "reporting"), List.of(writeAll(AUDIENCE))),
            new ClientWithPermissions(new Client("c-2", "zeebe"), List.of(writeAll("zeebe-api")))),
        List.of(),
        List.of(
            new TenantWithMembers(
                new Tenant("<default>", "Default"), List.of(), List.of(), List.of()),
            new TenantWithMembers(
                new Tenant("tenant-a", "Tenant A"),
                List.of(ALICE),
                List.of(ANALYSTS),
                List.of(new Client("c-1", "reporting"))),
            new TenantWithMembers(
                new Tenant("a-tenant-id-that-is-longer-than-31-chars", "Too long"),
                List.of(ALICE),
                List.of(),
                List.of())));
  }
}
