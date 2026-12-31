/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static io.camunda.optimize.EntraManagementIdentityTestFixture.ALICE;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.CI_PIPELINE;
import static io.camunda.optimize.EntraManagementIdentityTestFixture.FRANK;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.EntraManagementIdentityTestFixture;
import io.camunda.security.core.oidc.OidcPrincipalLoader;
import java.util.Base64;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

/**
 * The claims of real Entra tokens that the migration and the access store rely on: how a user is
 * told from a client, which claims a rule can match, and what an overflowing group list leaves.
 */
@Tag("ccsm-test")
@EnabledIf("io.camunda.optimize.EntraManagementIdentityTestFixture#configured")
class MiEntraTokenClaimsIT {

  private static final ObjectMapper JSON = new ObjectMapper();

  @BeforeAll
  static void readEnvironment() {
    EntraManagementIdentityTestFixture.loadEnv();
  }

  @Test
  void shouldCarryTheSignInAppAsAzpInAUserToken() throws Exception {
    // given the claims the chart sets for Optimize on Entra
    final var principals = new OidcPrincipalLoader("preferred_username", "azp");

    // when
    final var user = principals.load(claims(EntraManagementIdentityTestFixture.userToken(ALICE)));

    // then a user token has both claims, so only prefer-username-claim makes it a user
    assertThat(user.username()).isEqualTo(EntraManagementIdentityTestFixture.upn(ALICE));
    assertThat(user.clientId()).isEqualTo(EntraManagementIdentityTestFixture.optimizeClientId());
  }

  @Test
  void shouldCarryNoUserNameInAClientToken() throws Exception {
    // given
    final var principals = new OidcPrincipalLoader("preferred_username", "azp");

    // when
    final Map<String, Object> claims =
        claims(EntraManagementIdentityTestFixture.clientToken(CI_PIPELINE));
    final var client = principals.load(claims);

    // then prefer-username-claim keeps a client a client
    assertThat(client.username()).isNull();
    assertThat(client.clientId())
        .isEqualTo(EntraManagementIdentityTestFixture.clientId(CI_PIPELINE));
    assertThat(claims.get("oid")).isEqualTo(claims.get("sub"));
  }

  @Test
  void shouldNameAUserByAStableObjectIdButAPairwiseSubject() throws Exception {
    // when
    final Map<String, Object> claims = claims(EntraManagementIdentityTestFixture.userToken(ALICE));

    // then a rule on oid matches the user everywhere, a rule on sub only for this app
    assertThat(claims.get("oid")).isNotNull().isNotEqualTo(claims.get("sub"));
  }

  @Test
  void shouldListTheGroupIdsInAUserToken() throws Exception {
    // when
    final Map<String, Object> claims = claims(EntraManagementIdentityTestFixture.userToken(ALICE));

    // then
    assertThat(claims.get("groups"))
        .asList()
        .contains(EntraManagementIdentityTestFixture.optimizeUsersGroup());
  }

  @Test
  void shouldDropTheGroupsOfAUserInMoreGroupsThanATokenHolds() throws Exception {
    // when
    final Map<String, Object> claims = claims(EntraManagementIdentityTestFixture.userToken(FRANK));

    // then a rule on groups never matches frank: Entra points to Graph instead
    assertThat(claims).doesNotContainKey("groups").containsKey("_claim_names");
  }

  private static Map<String, Object> claims(final String token) throws Exception {
    return JSON.readValue(
        Base64.getUrlDecoder().decode(token.split("\\.")[1]), new TypeReference<>() {});
  }
}
