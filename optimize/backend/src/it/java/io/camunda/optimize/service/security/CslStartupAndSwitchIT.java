/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security;

import static io.camunda.optimize.service.util.configuration.ConfigurationServiceConstants.CCSM_PROFILE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.optimize.AbstractIT;
import io.camunda.optimize.CslTestProperties;
import io.camunda.optimize.service.exceptions.OptimizeConfigurationException;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * The two settings that decide whether the access store runs at all: Optimize refuses to start when
 * nobody holds {@code optimize-admin} (with the store deciding access), and with Management
 * Identity deciding access the access admin API is not served.
 *
 * <p>Each test starts the instance it needs, so this class does not extend {@code
 * AbstractCslAccessIT}, which starts one before each test.
 */
@Tag("ccsm-test")
@ActiveProfiles(CCSM_PROFILE)
public class CslStartupAndSwitchIT extends AbstractIT {

  @Override
  protected void startAndUseNewOptimizeInstance() {
    start(CslTestProperties.accessStore().seededAdminRole(AbstractCslAccessIT.SEEDED_ADMIN));
  }

  @Test
  void shouldRefuseToStartWhenNobodyHoldsTheAdminGrant() {
    // when / then
    assertThatThrownBy(() -> start(CslTestProperties.accessStore()))
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessageContaining("optimize-admin");
  }

  @Test
  void shouldStartWhenTheAdminRoleHasAMember() {
    // when / then
    assertThatCode(this::startAndUseNewOptimizeInstance).doesNotThrowAnyException();
  }

  @Test
  void shouldStartWhenAUserHoldsBothGrantsWithoutTheAdminRole() {
    // given the grants come from the configuration, and no admin role exists
    final var properties =
        CslTestProperties.accessStore()
            .configuredGrant(AuthorizationOwnerType.USER, "alice", "optimize")
            .configuredGrant(AuthorizationOwnerType.USER, "alice", "optimize-admin");

    // when / then
    assertThatCode(() -> start(properties)).doesNotThrowAnyException();
  }

  @Test
  void shouldServeTheAdminApiWhileTheAccessStoreDecidesAccess() {
    // when
    startAndUseNewOptimizeInstance();

    // then
    assertThat(adminRoutes()).contains("/api/admin/roles", "/api/admin/authorizations");
  }

  @Test
  void shouldNotServeTheAdminApiWhileManagementIdentityDecidesAccess() {
    // when
    start(CslTestProperties.managementIdentity());

    // then no route of the admin API exists.
    assertThat(adminRoutes()).isEmpty();
  }

  private void start(final CslTestProperties properties) {
    startAndUseNewOptimizeInstance(properties.build(), CCSM_PROFILE);
  }

  private Set<String> adminRoutes() {
    return embeddedOptimizeExtension
        .getApplicationContext()
        .getBeansOfType(RequestMappingHandlerMapping.class)
        .values()
        .stream()
        .flatMap(mapping -> mapping.getHandlerMethods().keySet().stream())
        .flatMap(info -> info.getPatternValues().stream())
        .filter(pattern -> pattern.startsWith("/api/admin/"))
        .collect(Collectors.toSet());
  }
}
