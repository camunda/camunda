/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static io.camunda.optimize.ManagementIdentityTestFixture.ALICE;
import static io.camunda.optimize.ManagementIdentityTestFixture.READ_CLIENT;
import static io.camunda.optimize.ManagementIdentityTestFixture.REPORTING;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.ManagementIdentityTestFixture;
import io.camunda.security.core.oidc.OidcPrincipalLoader;
import java.net.URI;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The migration names users and clients by the claims that Optimize then reads from real Keycloak
 * tokens. These tests check, on the tokens of the Management Identity fixture, the two assumptions
 * the plan relies on: a user's {@code sub} is its Management Identity id (E4), and {@code
 * client_id} tells clients from users (H8).
 */
@Tag("ccsm-test")
class MiTokenClaimsIT {

  private static final ObjectMapper JSON = new ObjectMapper();

  @Test
  void shouldNameAUserInTheTokenAsManagementIdentityDoes() throws Exception {
    // given
    final Map<String, Object> miUser =
        miUsers().stream().filter(user -> ALICE.equals(user.get("username"))).findFirst().get();

    // when
    final Map<String, Object> claims = claims(ManagementIdentityTestFixture.userToken(ALICE));

    // then
    assertThat(claims)
        .containsEntry("sub", miUser.get("id"))
        .containsEntry("preferred_username", miUser.get("username"))
        .containsEntry("email", miUser.get("email"));
  }

  @Test
  void shouldTellClientsFromUsersByTheClientIdClaim() throws Exception {
    // given the claims of the migration and of Optimize
    final var principals = new OidcPrincipalLoader("preferred_username", "client_id");

    // when
    final var user = principals.load(claims(ManagementIdentityTestFixture.userToken(ALICE)));
    final var client =
        principals.load(claims(ManagementIdentityTestFixture.clientToken(REPORTING)));

    // then a user token carries no client id, so it is never taken for a client
    assertThat(user.username()).isEqualTo(ALICE);
    assertThat(user.clientId()).isNull();
    // and a client token is the client, unless prefer-username-claim makes it its service account
    assertThat(client.clientId()).isEqualTo(REPORTING);
    assertThat(client.username()).isEqualTo("service-account-" + REPORTING);
  }

  private static List<Map<String, Object>> miUsers() throws Exception {
    final String body =
        ManagementIdentityTestFixture.sendWithBearer(
                URI.create(ManagementIdentityTestFixture.identityUrl() + "/api/users"),
                ManagementIdentityTestFixture.clientToken(READ_CLIENT),
                "GET",
                null)
            .body();
    return JSON.readValue(body, new TypeReference<>() {});
  }

  private static Map<String, Object> claims(final String token) throws Exception {
    return JSON.readValue(
        Base64.getUrlDecoder().decode(token.split("\\.")[1]), new TypeReference<>() {});
  }
}
