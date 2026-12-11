/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static io.camunda.optimize.service.util.configuration.ConfigurationServiceConstants.CCSM_PROFILE;

import io.camunda.optimize.AbstractIT;
import io.camunda.optimize.CslTestProperties;
import io.camunda.optimize.KeycloakTestFixture;
import io.camunda.optimize.dto.optimize.access.AuthorizationDto;
import io.camunda.optimize.service.security.access.AuthorizationAdminService;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import java.net.URI;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.springframework.test.context.ActiveProfiles;

/**
 * Starts Optimize with its access store deciding access, against a real Keycloak, before each test.
 * The tests give access through the services of the access store and then call the API with the
 * token or the session of a user.
 *
 * <p>Extends {@code AbstractIT} and not {@code AbstractCCSMIT}, and restarts the application
 * instead of using {@code @TestPropertySource}, for the reasons in {@code CslDefaultEnabledIT}.
 */
@Tag("ccsm-test")
@ActiveProfiles(CCSM_PROFILE)
abstract class AbstractCslAccessIT extends AbstractIT {

  /** The member of the {@code admin} role that startup needs; no test logs in as this user. */
  static final String SEEDED_ADMIN = "root";

  /** An endpoint that needs {@code optimize}. */
  static final String NORMAL_API = "/api/report";

  /** An endpoint that needs {@code optimize-admin} on top. */
  static final String ADMIN_API = "/api/admin/roles";

  static final int OK = 200;
  static final int UNAUTHORIZED = 401;
  static final int FORBIDDEN = 403;

  /** The properties of the instance that starts before each test. */
  protected CslTestProperties properties() {
    return CslTestProperties.accessStore().seededAdminRole(SEEDED_ADMIN);
  }

  @Override
  protected void startAndUseNewOptimizeInstance() {
    startAndUseNewOptimizeInstance(properties().build(), CCSM_PROFILE);
  }

  @BeforeEach
  void bootWithTheAccessStore() {
    startAndUseNewOptimizeInstance();
  }

  URI appBase() {
    return embeddedOptimizeExtension.getRequestExecutor().getWebTarget().getUri().resolve("/");
  }

  HttpResponse<String> bearerResponse(final String user, final String path) throws Exception {
    return KeycloakTestFixture.getWithBearer(appBase(), KeycloakTestFixture.userToken(user), path);
  }

  int bearerStatus(final String user, final String path) throws Exception {
    return bearerResponse(user, path).statusCode();
  }

  /** Grants {@code component} to the owner. */
  AuthorizationDto grant(
      final AuthorizationOwnerType ownerType, final String ownerId, final String component) {
    return embeddedOptimizeExtension
        .getBean(AuthorizationAdminService.class)
        .grant(ownerType, ownerId, component);
  }
}
