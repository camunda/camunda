/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static io.camunda.optimize.EntraManagementIdentityTestFixture.OTHER_CLIENT;
import static io.camunda.optimize.service.util.configuration.ConfigurationServiceConstants.CCSM_PROFILE;
import static io.camunda.optimize.service.util.mapper.ObjectMapperFactory.OPTIMIZE_MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.camunda.optimize.AbstractIT;
import io.camunda.optimize.CslTestProperties;
import io.camunda.optimize.EntraManagementIdentityTestFixture;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.test.context.ActiveProfiles;

/**
 * Which Entra tokens Optimize accepts once the access store decides, with no access migrated. The
 * Helm chart adds the Web Modeler API to the audiences Optimize accepts, so a client with a token
 * for Web Modeler also gets into Optimize while clients skip the access check (findings 13, 20).
 */
@Tag("ccsm-test")
@ActiveProfiles(CCSM_PROFILE)
@EnabledIf("io.camunda.optimize.EntraManagementIdentityTestFixture#configured")
public class MiEntraTokenAcceptanceIT extends AbstractIT {

  private static final String NORMAL_API = "/api/report";

  @BeforeAll
  static void loadEntraSettings() {
    EntraManagementIdentityTestFixture.loadEnv();
  }

  @Override
  protected void startAndUseNewOptimizeInstance() {
    // each test starts the instance it needs
  }

  @Test
  void shouldLetAClientInWithAWebModelerTokenWhenTheChartAddsTheWebModelerAudience()
      throws Exception {
    // given the audiences of the Helm chart
    startAndUseNewOptimizeInstance(
        storeMode(
            EntraManagementIdentityTestFixture.optimizeAudience()
                + ","
                + EntraManagementIdentityTestFixture.webModelerAudience()),
        CCSM_PROFILE);

    // when
    final int status = status(webModelerToken());

    // then
    assertThat(status).isEqualTo(200);
  }

  @Test
  void shouldRejectAWebModelerTokenWhenOnlyTheOptimizeAudienceIsAccepted() throws Exception {
    // given
    startAndUseNewOptimizeInstance(
        storeMode(EntraManagementIdentityTestFixture.optimizeAudience()), CCSM_PROFILE);

    // when
    final int webModeler = status(webModelerToken());
    final int optimize = status(EntraManagementIdentityTestFixture.clientToken(OTHER_CLIENT));

    // then the client still gets in with an Optimize token, as no access check applies to it
    assertThat(webModeler).isEqualTo(401);
    assertThat(optimize).isEqualTo(200);
  }

  /**
   * Entra issues a v1 token only when the Optimize app does not ask for v2 in its manifest, the
   * default of a new app registration. Its issuer is the v1 one, so Optimize rejects it.
   */
  @Test
  void shouldRejectAVersionOneToken() throws Exception {
    // given
    final String token = EntraManagementIdentityTestFixture.v1ClientToken(OTHER_CLIENT);
    assumeTrue(
        "1.0".equals(claims(token).get("ver")),
        "the Optimize app asks for v2 tokens, so Entra issues no v1 token");
    startAndUseNewOptimizeInstance(
        storeMode(EntraManagementIdentityTestFixture.optimizeAudience()), CCSM_PROFILE);

    // when
    final int status = status(token);

    // then
    assertThat(status).isEqualTo(401);
  }

  private static String webModelerToken() {
    return EntraManagementIdentityTestFixture.clientToken(
        OTHER_CLIENT,
        "api://" + EntraManagementIdentityTestFixture.webModelerAudience() + "/.default");
  }

  private static Map<String, String> storeMode(final String audiences) {
    final Map<String, String> properties = new HashMap<>();
    properties.putAll(CslTestProperties.accessStore().seededAdminRole("admin").build());
    properties.putAll(EntraManagementIdentityTestFixture.oidcProperties());
    properties.put("camunda.security.authentication.oidc.audiences", audiences);
    return properties;
  }

  private static Map<?, ?> claims(final String token) throws Exception {
    return OPTIMIZE_MAPPER.readValue(
        Base64.getUrlDecoder().decode(token.split("\\.")[1]), Map.class);
  }

  private int status(final String token) throws Exception {
    final URI appBase =
        embeddedOptimizeExtension.getRequestExecutor().getWebTarget().getUri().resolve("/");
    try (final var http = HttpClient.newHttpClient()) {
      return http.send(
              HttpRequest.newBuilder(appBase.resolve(NORMAL_API))
                  .header("Accept", "application/json")
                  .header("Authorization", "Bearer " + token)
                  .GET()
                  .build(),
              BodyHandlers.discarding())
          .statusCode();
    }
  }
}
