/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize;

import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/**
 * The properties that start Optimize against {@link KeycloakTestFixture} with CSL on. The property
 * names live here so that the ITs do not repeat them.
 */
public final class CslTestProperties {

  private static final String SECURITY = "camunda.security.";
  private static final String INITIALIZATION = SECURITY + "initialization.";

  private final Map<String, String> properties = new HashMap<>();
  private int configuredGrants;

  private CslTestProperties(final boolean managementIdentity) {
    properties.putAll(KeycloakTestFixture.oidcProperties());
    properties.put("optimize.security.csl.enabled", "true");
    properties.put(
        "optimize.security.management-identity.enabled", String.valueOf(managementIdentity));
  }

  /** Optimize's own access store decides who gets in. */
  public static CslTestProperties accessStore() {
    return new CslTestProperties(false);
  }

  /**
   * Management Identity decides who gets in. It reads {@code camunda.identity} besides the OIDC
   * settings.
   */
  public static CslTestProperties managementIdentity() {
    final var instance = new CslTestProperties(true);
    instance.properties.putAll(KeycloakTestFixture.identityProperties());
    return instance;
  }

  /** The {@code admin} role is created with both grants and this user as its member. */
  public CslTestProperties seededAdminRole(final String user) {
    properties.put(INITIALIZATION + "default-roles.admin.users", user);
    return this;
  }

  /** A grant of one component, given by the configuration. */
  public CslTestProperties configuredGrant(
      final AuthorizationOwnerType ownerType, final String ownerId, final String component) {
    final String prefix = INITIALIZATION + "authorizations[" + configuredGrants++ + "].";
    properties.put(prefix + "owner-type", ownerType.name());
    properties.put(prefix + "owner-id", ownerId);
    properties.put(prefix + "resource-type", "COMPONENT");
    properties.put(prefix + "resource-id", component);
    properties.put(prefix + "permissions[0]", "ACCESS");
    return this;
  }

  /** The groups of a user come from this claim of the token, and no group is stored. */
  public CslTestProperties groupsClaim(final String claim) {
    properties.put(SECURITY + "authentication.oidc.groups-claim", claim);
    return this;
  }

  /** How often an open session reloads the groups of its user. CSL defaults to 30 seconds. */
  public CslTestProperties authenticationRefreshInterval(final Duration interval) {
    properties.put(
        SECURITY + "authentication.authentication-refresh-interval", interval.toString());
    return this;
  }

  public Map<String, String> build() {
    return Map.copyOf(properties);
  }
}
