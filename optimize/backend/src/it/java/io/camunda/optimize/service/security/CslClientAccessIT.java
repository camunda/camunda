/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.KeycloakTestFixture;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import org.junit.jupiter.api.Test;

/**
 * A service client reaches the normal endpoints as it did before the access store, with no grant at
 * all. The access admin API still needs {@code optimize-admin}, for a client as for a user. A
 * client has no session, so only the bearer path applies.
 */
public class CslClientAccessIT extends AbstractCslAccessIT {

  private static final String CLIENT_WITHOUT_GRANT = "m2m-no-grant";
  private static final String CLIENT_WITH_ADMIN_GRANT = "m2m-admin";

  private int clientStatus(final String clientId, final String path) throws Exception {
    return KeycloakTestFixture.getWithBearer(
            appBase(), KeycloakTestFixture.clientToken(clientId), path)
        .statusCode();
  }

  @Test
  void shouldServeANormalEndpointToAClientThatHoldsNoGrant() throws Exception {
    // when / then
    assertThat(clientStatus(CLIENT_WITHOUT_GRANT, NORMAL_API)).isEqualTo(OK);
  }

  @Test
  void shouldNotTreatAUserTokenAsAClient() throws Exception {
    // when / then a user without grants is not let in, unlike a client in the warning period
    assertThat(bearerResponse("alice", NORMAL_API).statusCode()).isNotEqualTo(OK);
  }

  @Test
  void shouldRefuseTheAdminApiToAClientWithoutTheAdminGrant() throws Exception {
    // when / then
    assertThat(clientStatus(CLIENT_WITHOUT_GRANT, ADMIN_API)).isEqualTo(FORBIDDEN);
  }

  @Test
  void shouldServeTheAdminApiToAClientThatHoldsTheAdminGrant() throws Exception {
    // given
    grant(AuthorizationOwnerType.CLIENT, CLIENT_WITH_ADMIN_GRANT, "optimize-admin");

    // when / then
    assertThat(clientStatus(CLIENT_WITH_ADMIN_GRANT, ADMIN_API)).isEqualTo(OK);
  }
}
