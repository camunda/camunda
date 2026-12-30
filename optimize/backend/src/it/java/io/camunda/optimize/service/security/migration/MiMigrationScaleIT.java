/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import static io.camunda.optimize.service.util.configuration.ConfigurationServiceConstants.CCSM_PROFILE;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.AbstractIT;
import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.db.repository.TenantRepository;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.test.context.ActiveProfiles;

/**
 * Times the migration of a large Management Identity against the real store, to decide whether the
 * one-document-at-a-time writes are fast enough for an upgrade (C2). Set {@code mi.scale.users} to
 * measure other sizes.
 */
@Tag("ccsm-test")
@ActiveProfiles(CCSM_PROFILE)
class MiMigrationScaleIT extends AbstractIT {

  private static final Logger LOG = LoggerFactory.getLogger(MiMigrationScaleIT.class);
  private static final String AUDIENCE = "optimize-api";
  private static final Role OPTIMIZE = new Role("Optimize", null);
  private static final Role OPTIMIZE_ADMINS = new Role("Optimize Admins", null);
  private static final Role OPERATE = new Role("Operate", null);
  private static final int USERS_PER_GROUP = 100;
  private static final int TENANTS = 20;
  private static final int CLIENTS = 20;

  @Override
  protected void startAndUseNewOptimizeInstance() {
    startAndUseNewOptimizeInstance(new HashMap<>(), CCSM_PROFILE);
  }

  @Test
  void shouldMigrateAManagementIdentityWithThousandsOfUsersAndRedoItWithoutWrites() {
    // given
    final int users = Integer.getInteger("mi.scale.users", 5_000);
    final Snapshot snapshot = snapshot(users);
    final MigrationApplier applier = applier();

    // when
    final long planStart = System.nanoTime();
    final Plan plan = MigrationPlanner.plan(snapshot, config());
    final long planned = System.nanoTime();
    final int created = applier.apply(plan);
    final long applied = System.nanoTime();
    final int createdAgain = applier.apply(plan);
    final long reapplied = System.nanoTime();

    // then
    final int documents =
        plan.roles().size()
            + plan.groups().size()
            + plan.tenants().size()
            + plan.mappingRules().size()
            + plan.members().size()
            + plan.authorizations().size();
    LOG.info(
        "MI migration of {} users: {} documents ({} members); plan {} ms, apply {} ms, redo {} ms",
        users,
        documents,
        plan.members().size(),
        millis(planStart, planned),
        millis(planned, applied),
        millis(applied, reapplied));
    assertThat(plan.hasBlocker()).isFalse();
    assertThat(created).isEqualTo(documents);
    assertThat(createdAgain).isZero();
  }

  private MigrationApplier applier() {
    return new MigrationApplier(
        embeddedOptimizeExtension.getBean(RoleRepository.class),
        embeddedOptimizeExtension.getBean(GroupRepository.class),
        embeddedOptimizeExtension.getBean(TenantRepository.class),
        embeddedOptimizeExtension.getBean(MappingRuleRepository.class),
        embeddedOptimizeExtension.getBean(AuthorizationRepository.class));
  }

  /**
   * Every user is in one group and two tenants; every other user has the Optimize role directly,
   * the rest through their group. Each group is in one tenant.
   */
  private static Snapshot snapshot(final int userCount) {
    final List<User> users =
        IntStream.range(0, userCount)
            .mapToObj(i -> new User("u-" + i, "user" + i, "User " + i, "user" + i + "@corp.io"))
            .toList();
    final List<Tenant> tenants =
        IntStream.range(0, TENANTS).mapToObj(i -> new Tenant("t-" + i, "Tenant " + i)).toList();
    final List<Client> clients =
        IntStream.range(0, CLIENTS).mapToObj(i -> new Client("c-" + i, "client-" + i)).toList();

    final List<UserWithRoles> usersWithRoles = new ArrayList<>();
    for (int i = 0; i < userCount; i++) {
      final List<Role> roles =
          i < 5 ? List.of(OPTIMIZE_ADMINS) : i % 2 == 0 ? List.of(OPTIMIZE) : List.of(OPERATE);
      usersWithRoles.add(new UserWithRoles(users.get(i), roles));
    }

    final List<Group> groups = new ArrayList<>();
    final List<GroupWithRolesAndUsers> groupsWithMembers = new ArrayList<>();
    for (int first = 0; first < userCount; first += USERS_PER_GROUP) {
      final Group group = new Group("g-" + groups.size(), "group" + groups.size());
      groups.add(group);
      groupsWithMembers.add(
          new GroupWithRolesAndUsers(
              group,
              List.of(OPTIMIZE),
              users.subList(first, Math.min(first + USERS_PER_GROUP, userCount))));
    }

    final List<TenantWithMembers> tenantsWithMembers = new ArrayList<>();
    for (int t = 0; t < TENANTS; t++) {
      final int tenant = t;
      tenantsWithMembers.add(
          new TenantWithMembers(
              tenants.get(t),
              IntStream.range(0, userCount)
                  .filter(i -> i % TENANTS == tenant || (i + 1) % TENANTS == tenant)
                  .mapToObj(users::get)
                  .toList(),
              IntStream.range(0, groups.size())
                  .filter(g -> g % TENANTS == tenant)
                  .mapToObj(groups::get)
                  .toList(),
              List.of(clients.get(t))));
    }

    return new Snapshot(
        Mode.KEYCLOAK,
        List.of(
            new RoleWithPermissions(OPTIMIZE, List.of(new Permission("write:*", AUDIENCE))),
            new RoleWithPermissions(OPTIMIZE_ADMINS, List.of(new Permission("write:*", AUDIENCE))),
            new RoleWithPermissions(OPERATE, List.of(new Permission("write:*", "operate-api")))),
        usersWithRoles,
        groupsWithMembers,
        clients.stream()
            .map(
                client ->
                    new ClientWithPermissions(client, List.of(new Permission("write:*", AUDIENCE))))
            .toList(),
        List.of(),
        tenantsWithMembers);
  }

  private static MigrationPlanner.Config config() {
    final var properties = new CamundaSecurityLibraryProperties();
    return new MigrationPlanner.Config(
        AUDIENCE,
        "preferred_username",
        "client_id",
        false,
        false,
        properties.getCompiledIdValidationPattern(),
        properties.getCompiledGroupIdValidationPattern(),
        Set.of(OPTIMIZE_ADMINS.name()),
        false,
        SeededAccess.none());
  }

  private static long millis(final long from, final long to) {
    return (to - from) / 1_000_000;
  }
}
