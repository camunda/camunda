/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.CslTestProperties;
import io.camunda.optimize.KeycloakTestFixture;
import io.camunda.optimize.KeycloakTestFixture.Session;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * With a groups claim configured, Optimize reads the groups of a user from the token, so no group
 * is stored. The grants of a group are still stored, with the name of the group as owner, and apply
 * to every user whose token names the group. The realm puts {@code erin} in the group {@code
 * ops-team}, and the token of the login client carries it in {@code groups}.
 */
public class CslGroupsClaimIT extends AbstractCslAccessIT {

  private static final String GROUP = "ops-team";
  private static final String MEMBER = "erin";
  private static final String NOT_A_MEMBER = "alice";

  @Override
  protected CslTestProperties properties() {
    return super.properties().groupsClaim("groups");
  }

  @BeforeEach
  void grantBothComponentsToTheGroup() throws Exception {
    grant(AuthorizationOwnerType.GROUP, GROUP, "optimize");
    grant(AuthorizationOwnerType.GROUP, GROUP, "optimize-admin");
  }

  @Test
  void shouldGiveAccessToAUserWhoseTokenNamesTheGroup() throws Exception {
    // when / then
    assertThat(bearerStatus(MEMBER, ADMIN_API)).as("bearer").isEqualTo(OK);
    try (final Session session = KeycloakTestFixture.login(appBase(), MEMBER)) {
      assertThat(session.get(ADMIN_API).statusCode()).as("session").isEqualTo(OK);
    }
  }

  @Test
  void shouldRefuseAUserWhoseTokenDoesNotNameTheGroup() throws Exception {
    // when / then
    assertThat(bearerStatus(NOT_A_MEMBER, ADMIN_API)).as("bearer").isEqualTo(UNAUTHORIZED);
    try (final Session session = KeycloakTestFixture.login(appBase(), NOT_A_MEMBER)) {
      assertThat(session.get(ADMIN_API).statusCode()).as("session").isEqualTo(FORBIDDEN);
    }
  }
}
