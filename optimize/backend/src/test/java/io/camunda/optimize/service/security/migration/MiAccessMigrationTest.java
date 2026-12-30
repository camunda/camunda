/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import static io.camunda.optimize.service.security.migration.MiFixtures.config;
import static io.camunda.optimize.service.security.migration.MiFixtures.snapshot;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.optimize.service.db.repository.AuthorizationRepository;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryAuthorizations;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryGroups;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryMappingRules;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryRoles;
import io.camunda.optimize.service.security.access.InMemoryAccessStore.InMemoryTenants;
import io.camunda.optimize.service.security.migration.MiAccessMigration.MiMigrationException;
import io.camunda.optimize.service.security.migration.mi.MiUnavailableException;
import io.camunda.optimize.service.security.migration.mi.SnapshotSource;
import io.camunda.optimize.service.util.configuration.MiMigrationConfiguration;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

class MiAccessMigrationTest {

  private static final MigrationPlanner.Config CONFIG = config("preferred_username", "client_id");

  private final Store store = new Store();
  private final MiMigrationConfiguration settings = settings();
  private int reads;

  @Test
  void shouldNotReadManagementIdentityWhenSkipped() {
    // given
    settings.setSkip(true);
    settings.setBaseUrl(null);

    // when
    final boolean migrated = migration(counting(MiFixtures::snapshot), CONFIG).run();

    // then
    assertThat(migrated).isFalse();
    assertThat(reads).isZero();
  }

  @Test
  void shouldSkipTheMigrationInSaaS() {
    // when
    final var skipped = MiAccessMigration.skipInSaaS(settings, "cloud");

    // then
    assertThat(skipped.isSkip()).isTrue();
  }

  @Test
  void shouldMigrateInSelfManaged() {
    // when / then
    assertThat(MiAccessMigration.skipInSaaS(settings(), "ccsm").isSkip()).isFalse();
    assertThat(MiAccessMigration.skipInSaaS(settings(), null).isSkip()).isFalse();
    assertThat(MiAccessMigration.skipInSaaS(settings(), "cloudy, ccsm").isSkip()).isFalse();
  }

  @Test
  void shouldStopTheUpgradeWhenManagementIdentityIsNotConfigured() {
    // given the chart's miMigration switch was left off
    settings.setBaseUrl("");

    // when / then
    assertThatThrownBy(() -> migration(counting(MiFixtures::snapshot), CONFIG).run())
        .isInstanceOf(MiMigrationException.class)
        .hasMessageContaining("optimize.miMigration.enabled=true")
        .hasMessageContaining("CAMUNDA_OPTIMIZE_MI_MIGRATION_SKIP");
    assertThat(reads).isZero();
  }

  @Test
  void shouldWaitForManagementIdentityToAnswer() {
    // given Management Identity answers on the third try
    final SnapshotSource startingUp =
        counting(
            () -> {
              if (reads < 3) {
                throw new MiUnavailableException("starting");
              }
              return snapshot();
            });

    // when
    final boolean migrated = migration(startingUp, CONFIG).run();

    // then
    assertThat(migrated).isTrue();
    assertThat(reads).isEqualTo(3);
    assertThat(store.roles.get("Optimize")).isPresent();
  }

  @Test
  void shouldStopTheUpgradeWhenManagementIdentityDoesNotAnswerInTime() {
    // given
    settings.setWaitTimeout("50ms");
    final SnapshotSource down =
        counting(
            () -> {
              throw new MiUnavailableException("down");
            });

    // when / then
    assertThatThrownBy(() -> migration(down, CONFIG).run())
        .isInstanceOf(MiMigrationException.class)
        .hasMessageContaining("within 50ms")
        .hasMessageContaining("down");
    assertThat(reads).isGreaterThan(1);
  }

  @Test
  void shouldStopTheUpgradeAndWriteNothingOnADryRun() {
    // given
    settings.setDryRun(true);

    // when / then
    assertThatThrownBy(() -> migration(MiFixtures::snapshot, CONFIG).run())
        .isInstanceOf(MiMigrationException.class)
        .hasMessageContaining("Dry run");
    assertThat(store.contents()).isEqualTo(new Store().contents());
  }

  @Test
  void shouldPlanWithoutWritingOrFailingOnAStandaloneDryRun() {
    // when
    final boolean wouldMigrate = migration(MiFixtures::snapshot, CONFIG).dryRun();

    // then
    assertThat(wouldMigrate).isTrue();
    assertThat(store.contents()).isEqualTo(new Store().contents());
  }

  @Test
  void shouldReportBlockersOnAStandaloneDryRun() {
    // when
    final boolean wouldMigrate =
        migration(MiFixtures::snapshot, MiFixtures.config("preferred_username", null)).dryRun();

    // then
    assertThat(wouldMigrate).isFalse();
    assertThat(store.contents()).isEqualTo(new Store().contents());
  }

  @Test
  void shouldStopTheUpgradeAndWriteNothingOnABlocker() {
    // given no admin in Management Identity nor in the seed
    final var noAdmin =
        new MigrationPlanner.Config(
            CONFIG.audience(),
            CONFIG.usernameClaim(),
            CONFIG.clientIdClaim(),
            false,
            CONFIG.groupsClaimConfigured(),
            CONFIG.idPattern(),
            CONFIG.groupIdPattern(),
            Set.of(),
            false,
            SeededAccess.none());

    // when / then
    assertThatThrownBy(() -> migration(MiFixtures::snapshot, noAdmin).run())
        .isInstanceOf(MiMigrationException.class)
        .hasMessageContaining("blockers");
    assertThat(store.contents()).isEqualTo(new Store().contents());
  }

  @Test
  void shouldCompleteAMigrationKilledAfterAnyWrite() {
    // given the store of a run that was never killed
    final Plan plan = MigrationPlanner.plan(snapshot(), CONFIG);
    final Store clean = new Store();
    final int writes = clean.applier.apply(plan);
    assertThat(writes).isPositive();

    for (int written = 0; written < writes; written++) {
      // given a run of the step that was killed after some of its writes
      final Store killed = new Store();
      final int killedAfter = written;
      assertThatThrownBy(() -> killed.killedAfter(killedAfter).apply(plan)).hasMessage("killed");

      // when the next run of the upgrade redoes the step
      new MiAccessMigration(settings, CONFIG, MiFixtures::snapshot, killed.applier, Duration.ZERO)
          .run();

      // then the store is the same as after a run that was never killed
      assertThat(killed.contents())
          .as("killed after %d of %d writes", killedAfter, writes)
          .isEqualTo(clean.contents());
    }
  }

  @Test
  void shouldPlanWithTheClaimsAndSeedOptimizeIsConfiguredWith() {
    // given camunda.security as the upgrade sees it, here from system properties
    final Map<String, String> security =
        Map.of(
            "camunda.security.authentication.oidc.username-claim", "preferred_username",
            "camunda.security.authentication.oidc.client-id-claim", "azp",
            "camunda.security.initialization.default-roles.admin.users[0]", "demo");
    security.forEach(System::setProperty);

    // when
    final MigrationPlanner.Config config;
    try {
      config =
          MiAccessMigration.plannerConfig(settings, MiAccessMigration.loadSecurityProperties());
    } finally {
      security.keySet().forEach(System::clearProperty);
    }

    // then
    assertThat(config.usernameClaim()).isEqualTo("preferred_username");
    assertThat(config.clientIdClaim()).isEqualTo("azp");
    assertThat(config.seedHasAdmin()).isTrue();
    assertThat(config.audience()).isEqualTo("optimize-api");
  }

  private MiAccessMigration migration(
      final SnapshotSource source, final MigrationPlanner.Config config) {
    return new MiAccessMigration(settings, config, source, store.applier, Duration.ofMillis(1));
  }

  private SnapshotSource counting(final SnapshotSource source) {
    return () -> {
      reads++;
      return source.read();
    };
  }

  private static MiMigrationConfiguration settings() {
    final var settings = new MiMigrationConfiguration();
    settings.setBaseUrl("http://identity:8080");
    settings.setTokenUrl("http://keycloak/token");
    settings.setClientId("optimize-mi-migration");
    settings.setClientSecret("secret");
    return settings;
  }

  private static final class Store {

    private static final Set<String> WRITES =
        Set.of("createIfAbsent", "insertIfAbsent", "addMember");

    private final InMemoryRoles roles = new InMemoryRoles();
    private final InMemoryGroups groups = new InMemoryGroups();
    private final InMemoryTenants tenants = new InMemoryTenants();
    private final InMemoryMappingRules mappingRules = new InMemoryMappingRules();
    private final InMemoryAuthorizations authorizations = new InMemoryAuthorizations();
    private final MigrationApplier applier =
        new MigrationApplier(roles, groups, tenants, mappingRules, authorizations);

    /** An applier on this store whose process dies after the given number of writes. */
    private MigrationApplier killedAfter(final int writes) {
      final AtomicInteger left = new AtomicInteger(writes);
      return new MigrationApplier(
          killing(RoleRepository.class, roles, left),
          killing(GroupRepository.class, groups, left),
          killing(TenantRepository.class, tenants, left),
          killing(MappingRuleRepository.class, mappingRules, left),
          killing(AuthorizationRepository.class, authorizations, left));
    }

    private static <T> T killing(final Class<T> type, final T store, final AtomicInteger left) {
      return type.cast(
          Proxy.newProxyInstance(
              type.getClassLoader(),
              new Class<?>[] {type},
              (proxy, method, args) -> {
                if (WRITES.contains(method.getName()) && left.getAndDecrement() <= 0) {
                  throw new IllegalStateException("killed");
                }
                try {
                  return method.invoke(store, args);
                } catch (final InvocationTargetException e) {
                  throw e.getCause();
                }
              }));
    }

    /** Every entity with its members, so two stores can be compared. */
    private Map<String, Object> contents() {
      return Map.of(
          "roles", withMembers(roles.getAll(), r -> r.roleId(), roles::getMembers),
          "groups", withMembers(groups.getAll(), g -> g.groupId(), groups::getMembers),
          "tenants", withMembers(tenants.getAll(), t -> t.tenantId(), tenants::getMembers),
          "mappingRules", Set.copyOf(mappingRules.getAll()),
          "authorizations", Set.copyOf(authorizations.getAll()));
    }

    private static <T> Map<T, Set<?>> withMembers(
        final List<T> parents,
        final Function<T, String> idOf,
        final Function<String, List<?>> membersOf) {
      return parents.stream()
          .collect(
              Collectors.toMap(
                  Function.identity(), parent -> Set.copyOf(membersOf.apply(idOf.apply(parent)))));
    }
  }
}
