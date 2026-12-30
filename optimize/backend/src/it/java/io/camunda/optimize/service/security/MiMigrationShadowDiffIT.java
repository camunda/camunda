/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static io.camunda.optimize.ManagementIdentityTestFixture.ALICE;
import static io.camunda.optimize.ManagementIdentityTestFixture.BOB;
import static io.camunda.optimize.ManagementIdentityTestFixture.CAROL;
import static io.camunda.optimize.ManagementIdentityTestFixture.ERIN;
import static io.camunda.optimize.ManagementIdentityTestFixture.READ_CLIENT;
import static io.camunda.optimize.ManagementIdentityTestFixture.REPORTING;
import static io.camunda.optimize.ManagementIdentityTestFixture.TENANT;
import static io.camunda.optimize.ManagementIdentityTestFixture.ZEEBE_WORKER;
import static io.camunda.optimize.service.util.configuration.ConfigurationServiceConstants.CCSM_PROFILE;
import static io.camunda.optimize.service.util.mapper.ObjectMapperFactory.OPTIMIZE_MAPPER;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.AbstractIT;
import io.camunda.optimize.CslTestProperties;
import io.camunda.optimize.ManagementIdentityTestFixture;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.db.repository.GroupRepository;
import io.camunda.optimize.service.db.repository.MappingRuleRepository;
import io.camunda.optimize.service.db.repository.RoleRepository;
import io.camunda.optimize.service.db.repository.TenantRepository;
import io.camunda.optimize.service.security.migration.MiAccessMigration;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.context.ActiveProfiles;

/**
 * The shadow decision diff: every principal of a real Management Identity gets a real token and is
 * asked what Optimize in Management Identity mode lets it do. Then the access of Management
 * Identity is migrated into Optimize's access store, as the upgrade step does it with a read-only
 * client, and the same principals are asked again. The two answers must be the same, except for the
 * differences that the migration plan lists.
 */
@Tag("ccsm-test")
@ActiveProfiles(CCSM_PROFILE)
public class MiMigrationShadowDiffIT extends AbstractIT {

  private static final org.slf4j.Logger LOG =
      LoggerFactory.getLogger(MiMigrationShadowDiffIT.class);
  private static final String NORMAL_API = "/api/report";
  private static final String ADMIN_API = "/api/admin/roles/Optimize_Admins";
  private static final String TENANT_API = "/api/business-value/targets/any?tenantId=";

  private static final List<String> USERS = List.of(ALICE, BOB, CAROL, ERIN);
  private static final String OPTIMIZE_ROLE = "Optimize";
  private static final List<String> CLIENTS = List.of(REPORTING, ZEEBE_WORKER);

  @Override
  protected void startAndUseNewOptimizeInstance() {
    // each test starts the instances it needs
  }

  @Test
  void shouldGiveEveryPrincipalTheSameAccessAfterTheMigrationAsManagementIdentityDid()
      throws Exception {
    // given Management Identity decides access
    startAndUseNewOptimizeInstance(managementIdentityMode(), CCSM_PROFILE);
    final var managementIdentityDecisions = observeAll();

    // when the upgrade migrates the access and the access store decides
    assertThat(migrate()).isTrue();
    startAndUseNewOptimizeInstance(storeMode(), CCSM_PROFILE);
    final var storeDecisions = observeAll();

    // then
    LOG.info("Shadow diff, Management Identity mode: {}", managementIdentityDecisions);
    LOG.info("Shadow diff, access store mode: {}", storeDecisions);
    final Map<String, Map<String, Object>> differences =
        diff(managementIdentityDecisions, storeDecisions);
    assertThat(differences).as("unexpected differences").isEmpty();

    // and the admin API, which only exists in the store mode, admits exactly the admin role
    assertThat(storeDecisions.get(CAROL).admin()).isEqualTo(200);
    assertThat(List.of(ALICE, BOB, ERIN))
        .allSatisfy(user -> assertThat(storeDecisions.get(user).admin()).isIn(401, 403));
  }

  @Test
  void shouldCreateNothingWhenAFailedUpgradeRunsTheMigrationAgain() {
    // given a migration that ran before the upgrade failed at a later step
    startAndUseNewOptimizeInstance(managementIdentityMode(), CCSM_PROFILE);
    migrate();
    final var storeAfterMigration = storeContents();

    // when the next run of the upgrade redoes the step
    migrate();

    // then
    assertThat(storeContents()).isEqualTo(storeAfterMigration);
  }

  @Test
  void shouldMigrateOnceWhenSeveralUpgradesRunTheMigrationAtTheSameTime() throws Exception {
    // given Management Identity decides access
    startAndUseNewOptimizeInstance(managementIdentityMode(), CCSM_PROFILE);
    final var managementIdentityDecisions = observeAll();

    // when several upgrades, each with its own Management Identity client, migrate at once
    final int upgrades = 4;
    final List<Boolean> migrated = migrateConcurrently(upgrades);
    final var storeAfterMigration = storeContents();

    // then every upgrade completes, and a later run finds nothing left to create
    assertThat(migrated).hasSize(upgrades).containsOnly(true);
    migrate();
    assertThat(storeContents()).isEqualTo(storeAfterMigration);

    // and the access store decides as Management Identity did
    startAndUseNewOptimizeInstance(storeMode(), CCSM_PROFILE);
    assertThat(diff(managementIdentityDecisions, observeAll())).isEmpty();
  }

  @Test
  void shouldRejectAClientWithoutTheOptimizeAudienceEvenWhenTheStoreGrantsIt() throws Exception {
    // given the read-only migration client, whose token is not for Optimize, is an admin
    final Map<String, String> properties = storeMode();
    properties.put("camunda.security.initialization.defaultRoles.admin.clients[0]", READ_CLIENT);
    startAndUseNewOptimizeInstance(properties, CCSM_PROFILE);
    final String withoutAudience = ManagementIdentityTestFixture.clientToken(READ_CLIENT);
    final String withAudience = ManagementIdentityTestFixture.clientToken(REPORTING);
    assertThat(audiences(withoutAudience)).isNotEmpty().doesNotContain("optimize-api");
    assertThat(audiences(withAudience)).contains("optimize-api");
    migrate();

    // when
    final int rejected = status(appBase(), withoutAudience, NORMAL_API);
    final int admitted = status(appBase(), withAudience, NORMAL_API);

    // then
    assertThat(rejected).isEqualTo(401);
    assertThat(admitted).isEqualTo(200);
  }

  @Test
  void shouldReadManagementIdentityButNothingElseWithTheMigrationClient() throws Exception {
    // given
    startAndUseNewOptimizeInstance(managementIdentityMode(), CCSM_PROFILE);
    final String token = ManagementIdentityTestFixture.clientToken(READ_CLIENT);
    final URI identity = URI.create(ManagementIdentityTestFixture.identityUrl());

    // when
    final int read = send(identity.resolve("/api/roles"), token, "GET", null);
    final int create =
        send(identity.resolve("/api/roles"), token, "POST", "{\"name\":\"intruder\"}");
    final int delete = send(identity.resolve("/api/roles/" + OPTIMIZE_ROLE), token, "DELETE", null);
    final int optimize = status(appBase(), token, NORMAL_API);

    // then
    assertThat(read).isEqualTo(200);
    assertThat(create).isEqualTo(403);
    assertThat(delete).isEqualTo(403);
    assertThat(optimize).isIn(401, 403);
  }

  private Map<String, String> managementIdentityMode() {
    final Map<String, String> properties = new HashMap<>();
    properties.putAll(CslTestProperties.managementIdentity().build());
    properties.putAll(ManagementIdentityTestFixture.oidcProperties());
    properties.putAll(ManagementIdentityTestFixture.identityProperties());
    return properties;
  }

  private Map<String, String> storeMode() {
    final Map<String, String> properties = new HashMap<>();
    properties.putAll(CslTestProperties.accessStore().build());
    properties.putAll(ManagementIdentityTestFixture.oidcProperties());
    return properties;
  }

  /**
   * Runs the migration with the wiring of the upgrade step. The upgrade binds camunda.security from
   * system properties, environment and config files, so the claims go in as system properties.
   */
  private boolean migrate() {
    final Map<String, String> claims = ManagementIdentityTestFixture.oidcProperties();
    final ConfigurationService configurationService =
        embeddedOptimizeExtension.getConfigurationService();
    claims.forEach(System::setProperty);
    configurationService.setMiMigrationConfiguration(
        ManagementIdentityTestFixture.migrationSettings());
    try {
      return MiAccessMigration.forUpgrade(
              embeddedOptimizeExtension.getBean(DatabaseClient.class),
              configurationService,
              OPTIMIZE_MAPPER)
          .run();
    } finally {
      claims.keySet().forEach(System::clearProperty);
      configurationService.setMiMigrationConfiguration(null);
    }
  }

  /** Starts every migration behind one barrier, so their reads and writes interleave. */
  private List<Boolean> migrateConcurrently(final int upgrades) throws Exception {
    final Map<String, String> claims = ManagementIdentityTestFixture.oidcProperties();
    final ConfigurationService configurationService =
        embeddedOptimizeExtension.getConfigurationService();
    claims.forEach(System::setProperty);
    configurationService.setMiMigrationConfiguration(
        ManagementIdentityTestFixture.migrationSettings());
    final var start = new CyclicBarrier(upgrades);
    final ExecutorService executor = Executors.newFixedThreadPool(upgrades);
    try {
      final List<Future<Boolean>> runs = new ArrayList<>();
      for (int i = 0; i < upgrades; i++) {
        final MiAccessMigration migration =
            MiAccessMigration.forUpgrade(
                embeddedOptimizeExtension.getBean(DatabaseClient.class),
                configurationService,
                OPTIMIZE_MAPPER);
        runs.add(
            executor.submit(
                () -> {
                  start.await();
                  return migration.run();
                }));
      }
      final List<Boolean> results = new ArrayList<>();
      for (final Future<Boolean> run : runs) {
        results.add(run.get(2, TimeUnit.MINUTES));
      }
      return results;
    } finally {
      executor.shutdownNow();
      claims.keySet().forEach(System::clearProperty);
      configurationService.setMiMigrationConfiguration(null);
    }
  }

  private static String audiences(final String token) {
    return new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), UTF_8)
        .replaceAll(".*\"aud\":(\\[[^]]*]|\"[^\"]*\").*", "$1");
  }

  private URI appBase() {
    return embeddedOptimizeExtension.getRequestExecutor().getWebTarget().getUri().resolve("/");
  }

  private static int send(final URI uri, final String token, final String method, final String body)
      throws Exception {
    return ManagementIdentityTestFixture.sendWithBearer(uri, token, method, body).statusCode();
  }

  private Map<String, Decision> observeAll() throws Exception {
    // multi-tenancy is read from the service configuration, not from the Spring properties
    embeddedOptimizeExtension.getConfigurationService().setMultiTenancyEnabled(true);
    final URI appBase = appBase();
    final Map<String, Decision> decisions = new LinkedHashMap<>();
    for (final String user : USERS) {
      decisions.put(user, observe(appBase, ManagementIdentityTestFixture.userToken(user)));
    }
    for (final String client : CLIENTS) {
      decisions.put(client, observe(appBase, ManagementIdentityTestFixture.clientToken(client)));
    }
    return decisions;
  }

  private static Decision observe(final URI appBase, final String token) throws Exception {
    return new Decision(
        status(appBase, token, NORMAL_API),
        status(appBase, token, ADMIN_API),
        status(appBase, token, TENANT_API + TENANT),
        status(appBase, token, TENANT_API + "not-" + TENANT));
  }

  private static int status(final URI appBase, final String token, final String path)
      throws Exception {
    return ManagementIdentityTestFixture.getWithBearer(appBase, token, path).statusCode();
  }

  /** The differences of the decisions that the migration is expected to keep, per principal. */
  private static Map<String, Map<String, Object>> diff(
      final Map<String, Decision> before, final Map<String, Decision> after) {
    final Map<String, Map<String, Object>> differences = new TreeMap<>();
    before.forEach(
        (principal, decision) -> {
          final Map<String, Object> changed = new TreeMap<>();
          final Decision now = after.get(principal);
          if (decision.report() != now.report()) {
            changed.put("report", decision.report() + " -> " + now.report());
          }
          if (decision.tenant() != now.tenant()) {
            changed.put("tenant", decision.tenant() + " -> " + now.tenant());
          }
          if (decision.otherTenant() != now.otherTenant()) {
            changed.put("otherTenant", decision.otherTenant() + " -> " + now.otherTenant());
          }
          if (!changed.isEmpty()) {
            differences.put(principal, changed);
          }
        });
    return differences;
  }

  private Map<String, Object> storeContents() {
    final var roles = embeddedOptimizeExtension.getBean(RoleRepository.class);
    final var groups = embeddedOptimizeExtension.getBean(GroupRepository.class);
    final var tenants = embeddedOptimizeExtension.getBean(TenantRepository.class);
    final Map<String, Object> contents = new TreeMap<>();
    roles
        .getAll()
        .forEach(
            role ->
                contents.put(
                    "role " + role.roleId(), role + "" + sorted(roles.getMembers(role.roleId()))));
    groups
        .getAll()
        .forEach(
            group ->
                contents.put(
                    "group " + group.groupId(),
                    group + "" + sorted(groups.getMembers(group.groupId()))));
    tenants
        .getAll()
        .forEach(
            tenant ->
                contents.put(
                    "tenant " + tenant.tenantId(),
                    tenant + "" + sorted(tenants.getMembers(tenant.tenantId()))));
    embeddedOptimizeExtension
        .getBean(MappingRuleRepository.class)
        .getAll()
        .forEach(rule -> contents.put("mapping rule " + rule.mappingRuleId(), rule));
    return contents;
  }

  /** Members in a fixed order: the repositories return them in no particular order. */
  private static List<String> sorted(final List<?> members) {
    return members.stream().map(String::valueOf).sorted().toList();
  }

  private record Decision(int report, int admin, int tenant, int otherTenant) {}
}
