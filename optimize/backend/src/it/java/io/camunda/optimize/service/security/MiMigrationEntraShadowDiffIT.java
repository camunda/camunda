/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static io.camunda.optimize.EntraManagementIdentityTestFixture.ALICE;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.BOB;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.CAROL;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.CI_PIPELINE;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.DAVE;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.ERIN;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.FRANK;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.OTHER_CLIENT;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.TENANT;
import static io.camunda.optimize.service.util.configuration.ConfigurationServiceConstants.CCSM_PROFILE;
import static io.camunda.optimize.service.util.mapper.ObjectMapperFactory.OPTIMIZE_MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.AbstractIT;
import io.camunda.optimize.CslTestProperties;
import io.camunda.optimize.EntraManagementIdentityTestFixture;
import io.camunda.optimize.service.db.DatabaseClient;
import io.camunda.optimize.service.security.migration.MiAccessMigration;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.slf4j.LoggerFactory;
import org.springframework.test.context.ActiveProfiles;

/**
 * The shadow decision diff of {@link MiMigrationShadowDiffIT} on a real Microsoft Entra ID tenant,
 * where Management Identity runs in OIDC mode and its mapping rules are the only source of access.
 * Every principal gets a real Entra token and asks Optimize in Management Identity mode, then the
 * rules are migrated and the access store answers. Both modes use the claims the docs recommend for
 * Entra ({@code prefer-username-claim}), the configuration without finding 18.
 */
@Tag("ccsm-test")
@ActiveProfiles(CCSM_PROFILE)
@EnabledIf("io.camunda.optimize.EntraManagementIdentityTestFixture#configured")
public class MiMigrationEntraShadowDiffIT extends AbstractIT {

  private static final org.slf4j.Logger LOG =
      LoggerFactory.getLogger(MiMigrationEntraShadowDiffIT.class);
  private static final String NORMAL_API = "/api/report";
  private static final String ADMIN_API = "/api/admin/roles/Optimize_Admins";
  private static final String TENANT_API = "/api/business-value/targets/any?tenantId=";

  private static final List<String> USERS = List.of(ALICE, BOB, CAROL, DAVE, ERIN, FRANK);
  private static final List<String> CLIENTS = List.of(CI_PIPELINE, OTHER_CLIENT);

  @BeforeAll
  static void startManagementIdentity() {
    EntraManagementIdentityTestFixture.start();
  }

  @Override
  protected void startAndUseNewOptimizeInstance() {
    // each test starts the instances it needs
  }

  @Test
  void shouldGiveEveryEntraPrincipalTheSameAccessAfterTheMigration() throws Exception {
    // given Management Identity decides access
    startAndUseNewOptimizeInstance(managementIdentityMode(), CCSM_PROFILE);
    final var managementIdentityDecisions = observeAll();

    // when the upgrade migrates the access and the access store decides
    assertThat(migrate()).isTrue();
    startAndUseNewOptimizeInstance(storeMode(), CCSM_PROFILE);
    final var storeDecisions = observeAll();

    // then
    LOG.info("Entra shadow diff, Management Identity mode: {}", managementIdentityDecisions);
    LOG.info("Entra shadow diff, access store mode: {}", storeDecisions);
    final Map<String, Map<String, Object>> differences =
        diff(managementIdentityDecisions, storeDecisions);
    LOG.info("Entra shadow diff, differences: {}", differences);
    assertThat(differences).as("unexpected differences").isEmpty();
    assertThat(storeDecisions.get(CAROL).admin()).isEqualTo(200);
  }

  private Map<String, String> managementIdentityMode() {
    final Map<String, String> properties = new HashMap<>();
    properties.putAll(CslTestProperties.managementIdentity().build());
    properties.putAll(EntraManagementIdentityTestFixture.oidcProperties());
    properties.putAll(EntraManagementIdentityTestFixture.identityProperties());
    return properties;
  }

  private Map<String, String> storeMode() {
    final Map<String, String> properties = new HashMap<>();
    properties.putAll(CslTestProperties.accessStore().build());
    properties.putAll(EntraManagementIdentityTestFixture.oidcProperties());
    return properties;
  }

  /** Runs the migration with the wiring of the upgrade step, as the Keycloak shadow diff does. */
  private boolean migrate() {
    final Map<String, String> claims = EntraManagementIdentityTestFixture.oidcProperties();
    final ConfigurationService configurationService =
        embeddedOptimizeExtension.getConfigurationService();
    claims.forEach(System::setProperty);
    configurationService.setMiMigrationConfiguration(
        EntraManagementIdentityTestFixture.migrationSettings());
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

  private URI appBase() {
    return embeddedOptimizeExtension.getRequestExecutor().getWebTarget().getUri().resolve("/");
  }

  private Map<String, Decision> observeAll() throws Exception {
    embeddedOptimizeExtension.getConfigurationService().setMultiTenancyEnabled(true);
    final URI appBase = appBase();
    final Map<String, Decision> decisions = new LinkedHashMap<>();
    for (final String user : USERS) {
      decisions.put(user, observe(appBase, EntraManagementIdentityTestFixture.userToken(user)));
    }
    for (final String client : CLIENTS) {
      decisions.put(
          client, observe(appBase, EntraManagementIdentityTestFixture.clientToken(client)));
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
    try (final var http = HttpClient.newHttpClient()) {
      return http.send(
              HttpRequest.newBuilder(appBase.resolve(path))
                  .header("Accept", "application/json")
                  .header("Authorization", "Bearer " + token)
                  .GET()
                  .build(),
              BodyHandlers.discarding())
          .statusCode();
    }
  }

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

  private record Decision(int report, int admin, int tenant, int otherTenant) {}
}
