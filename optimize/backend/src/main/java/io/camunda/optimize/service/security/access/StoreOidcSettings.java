/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.access;

import io.camunda.security.api.model.config.AuthenticationMethod;
import io.camunda.security.spring.CamundaSecurityLibraryProperties;
import java.util.ArrayList;
import java.util.List;

/**
 * The OIDC settings the access store needs to decide access safely. Optimize refuses to start in
 * store mode without them, and the Management Identity migration refuses to plan without them, so
 * both apply the same rule.
 */
public final class StoreOidcSettings {

  static final String AUDIENCES = "camunda.security.authentication.oidc.audiences";
  static final String CLIENT_ID_CLAIM = "camunda.security.authentication.oidc.client-id-claim";

  private StoreOidcSettings() {}

  /**
   * @return a message for each missing setting; empty when nothing is missing or OIDC is off
   */
  public static List<String> missing(final CamundaSecurityLibraryProperties security) {
    final var authentication = security.getAuthentication();
    if (authentication.getMethod() != AuthenticationMethod.OIDC) {
      return List.of();
    }
    final var oidc = authentication.getOidc();
    final List<String> missing = new ArrayList<>();
    if (oidc.getAudiences() == null || oidc.getAudiences().isEmpty()) {
      missing.add(
          AUDIENCES
              + " is empty, so a token of any client of the issuer would be accepted. Set it to"
              + " Optimize's audience.");
    }
    if (!oidc.isClientIdClaimSet()) {
      missing.add(
          CLIENT_ID_CLAIM
              + " is not set, so every client token would be read as a user and client grants"
              + " and tenants would never match. Set it to the claim that holds the client id,"
              + " e.g. client_id on Keycloak.");
    }
    return missing;
  }
}
