/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.security.auth;

import static io.camunda.security.entity.AuthenticationMethod.OIDC;
import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_ANONYMOUS_USER;
import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_CLIENT_ID;
import static io.camunda.zeebe.auth.Authorization.AUTHORIZED_USERNAME;
import static io.camunda.zeebe.auth.Authorization.IS_CAMUNDA_GROUPS_ENABLED;
import static io.camunda.zeebe.auth.Authorization.IS_CAMUNDA_USERS_ENABLED;
import static io.camunda.zeebe.auth.Authorization.USER_GROUPS_CLAIMS;
import static io.camunda.zeebe.auth.Authorization.USER_TOKEN_CLAIMS;

import io.camunda.security.configuration.AuthenticationConfiguration;
import io.camunda.security.configuration.SecurityConfiguration;
import java.util.HashMap;
import java.util.Map;

public class BrokerRequestAuthorizationConverter {

  private final AuthenticationConfiguration authenticationConfiguration;
  private final boolean camundaGroupsEnabled;
  private final boolean camundaUsersEnabled;

  public BrokerRequestAuthorizationConverter(final SecurityConfiguration securityConfiguration) {
    authenticationConfiguration = securityConfiguration.getAuthentication();
    // As soon as one provider has a groups claim, Camunda can't require the groups of that claim to
    // exist, whichever provider issued the token.
    camundaGroupsEnabled = !authenticationConfiguration.isExternalGroupsEnabled();
    camundaUsersEnabled = isCamundaUsersEnabled(securityConfiguration);
  }

  /**
   * Whether the user's groups are in the groups claim of the provider that issued their token. With
   * several OIDC providers, only some may have a groups claim.
   */
  private boolean readsGroupsFromClaim(final Map<String, Object> tokenClaims) {
    return authenticationConfiguration.getMethod() == OIDC
        && authenticationConfiguration
            .oidcForIssuer(TokenIssuer.of(tokenClaims))
            .isGroupsClaimConfigured();
  }

  protected boolean isCamundaUsersEnabled(final SecurityConfiguration securityConfiguration) {
    final var authenticationConfiguration = securityConfiguration.getAuthentication();
    return authenticationConfiguration.getMethod() != OIDC;
  }

  public Map<String, Object> convert(final CamundaAuthentication authentication) {

    final var authorization = new HashMap<String, Object>();
    if (authentication.isAnonymous()) {
      authorization.put(AUTHORIZED_ANONYMOUS_USER, true);
      // workaround for skip checking existence of user/group during migration
      authorization.put(IS_CAMUNDA_GROUPS_ENABLED, false);
      authorization.put(IS_CAMUNDA_USERS_ENABLED, false);
      return authorization;
    }

    authorization.put(IS_CAMUNDA_GROUPS_ENABLED, camundaGroupsEnabled);
    authorization.put(IS_CAMUNDA_USERS_ENABLED, camundaUsersEnabled);

    final var username = authentication.authenticatedUsername();
    final var clientId = authentication.authenticatedClientId();
    final var claims = authentication.claims();

    if (username != null) {
      authorization.put(AUTHORIZED_USERNAME, username);
    }

    if (clientId != null) {
      authorization.put(AUTHORIZED_CLIENT_ID, clientId);
    }

    if (readsGroupsFromClaim(claims)) {
      // authenticatedGroupIds() is lazy on the CamundaAuthentication record; resolve it only on
      // the OIDC token-claim path where the engine consumes group membership. On the
      // camundaGroupsEnabled path the engine resolves groups itself, so reading the field here
      // would trigger an avoidable DB lookup on every broker request.
      authorization.put(USER_GROUPS_CLAIMS, authentication.authenticatedGroupIds());
    }

    if (claims != null) {
      authorization.put(USER_TOKEN_CLAIMS, claims);
    }

    return authorization;
  }
}
