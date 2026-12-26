/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.authz.DefaultRole;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import io.camunda.service.RoleServices;
import io.camunda.service.registry.DefaultServiceRegistry;
import io.camunda.spring.utils.PhysicalTenantContext;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

class AdminUserPresenceAdapterTest {

  private static final String ADMIN_ROLE_ID = DefaultRole.ADMIN.getId();
  private static final String USER_MEMBERS = "users";

  private final RoleServices roleServices = mock(RoleServices.class);
  private final InitializationConfiguration initializationConfiguration =
      new InitializationConfiguration();
  private final AdminUserPresenceAdapter port =
      new AdminUserPresenceAdapter(
          DefaultServiceRegistry.of(b -> b.roleServices("default", roleServices)),
          initializationConfiguration,
          new MockEnvironment());

  @BeforeEach
  void setUp() {
    // Bind a plain request with no PT attribute — resolves to the "default" tenant.
    RequestContextHolder.setRequestAttributes(
        new ServletRequestAttributes(new MockHttpServletRequest()));
  }

  @AfterEach
  void tearDown() {
    RequestContextHolder.resetRequestAttributes();
  }

  @Test
  void shouldReturnTrueWhenInitializationConfiguresAdminUser() {
    // given
    final var defaultRoles = new HashMap<>(initializationConfiguration.getDefaultRoles());
    defaultRoles.put(ADMIN_ROLE_ID, Map.of(USER_MEMBERS, Set.of("admin")));
    initializationConfiguration.setDefaultRoles(defaultRoles);

    // when / then
    assertThat(port.adminUserExists()).isTrue();
    // no live lookup is required when initialization config carries an admin user
    verifyNoInteractions(roleServices);
  }

  @Test
  void shouldReturnTrueWhenInitializationConfiguresOnlyAdminGroup() {
    // given
    final var defaultRoles = new HashMap<>(initializationConfiguration.getDefaultRoles());
    defaultRoles.put(ADMIN_ROLE_ID, Map.of("groups", Set.of("admins"), USER_MEMBERS, Set.of()));
    initializationConfiguration.setDefaultRoles(defaultRoles);

    // when / then
    assertThat(port.adminUserExists()).isTrue();
    verifyNoInteractions(roleServices);
  }

  @Test
  void shouldReturnFalseWhenConfiguredAdminRoleHasNoMembers() {
    // given
    final var defaultRoles = new HashMap<>(initializationConfiguration.getDefaultRoles());
    defaultRoles.put(ADMIN_ROLE_ID, Map.of(USER_MEMBERS, Set.of(), "groups", Set.of()));
    initializationConfiguration.setDefaultRoles(defaultRoles);

    // when / then
    assertThat(port.adminUserExists()).isFalse();
  }

  @Test
  void shouldReturnTrueWhenLiveStoreReportsAdminMember() {
    // given
    when(roleServices.hasMembers(eq(ADMIN_ROLE_ID), any(CamundaAuthentication.class)))
        .thenReturn(true);

    // when / then
    assertThat(port.adminUserExists()).isTrue();
  }

  @Test
  void shouldReturnFalseWhenNoConfiguredOrLiveAdminUser() {
    // given
    when(roleServices.hasMembers(eq(ADMIN_ROLE_ID), any(CamundaAuthentication.class)))
        .thenReturn(false);

    // when / then
    assertThat(port.adminUserExists()).isFalse();
  }

  @Test
  void shouldReturnTrueWhenLiveStoreThrows() {
    // given — mirror AdminUserCheckFilter: don't block traffic on transient failures
    when(roleServices.hasMembers(eq(ADMIN_ROLE_ID), any(CamundaAuthentication.class)))
        .thenThrow(new RuntimeException("secondary storage down"));

    // when / then
    assertThat(port.adminUserExists()).isTrue();
  }

  @Test
  void shouldRouteAdminCheckToRequestPhysicalTenant() {
    // given — two tenants, request scoped to "tenanta"
    final var defaultRoleServices = mock(RoleServices.class);
    final var tenantARoleServices = mock(RoleServices.class);
    final var adapter =
        new AdminUserPresenceAdapter(
            DefaultServiceRegistry.of(
                b ->
                    b.roleServices("default", defaultRoleServices)
                        .roleServices("tenanta", tenantARoleServices)),
            initializationConfiguration,
            new MockEnvironment());
    final var request = new MockHttpServletRequest();
    PhysicalTenantContext.setPhysicalTenantId(request, "tenanta");
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    when(tenantARoleServices.hasMembers(eq(ADMIN_ROLE_ID), any(CamundaAuthentication.class)))
        .thenReturn(true);

    // when
    final var exists = adapter.adminUserExists();

    // then — admin presence resolved from the tenanta role services, not the default ones
    assertThat(exists).isTrue();
    verify(tenantARoleServices).hasMembers(eq(ADMIN_ROLE_ID), any(CamundaAuthentication.class));
    verifyNoInteractions(defaultRoleServices);
  }

  @Test
  void shouldNotApplyRootInitializationToOtherPhysicalTenants() {
    // given — the root initialization has an admin, "tenanta" has none
    final var defaultRoles = new HashMap<>(initializationConfiguration.getDefaultRoles());
    defaultRoles.put(ADMIN_ROLE_ID, Map.of(USER_MEMBERS, Set.of("admin")));
    initializationConfiguration.setDefaultRoles(defaultRoles);
    final var tenantARoleServices = mock(RoleServices.class);
    final var adapter = adapterForTenantA(tenantARoleServices, new MockEnvironment());

    // when
    final var exists = adapter.adminUserExists();

    // then
    assertThat(exists).isFalse();
    verify(tenantARoleServices).hasMembers(eq(ADMIN_ROLE_ID), any(CamundaAuthentication.class));
  }

  @Test
  void shouldReturnTrueWhenPhysicalTenantInitializationConfiguresAdminUser() {
    // given
    final var tenantARoleServices = mock(RoleServices.class);
    final var environment =
        new MockEnvironment()
            .withProperty(
                "camunda.physical-tenants.tenanta.security.initialization.default-roles.admin.users[0]",
                "alice");
    final var adapter = adapterForTenantA(tenantARoleServices, environment);

    // when
    final var exists = adapter.adminUserExists();

    // then
    assertThat(exists).isTrue();
    verifyNoInteractions(tenantARoleServices);
  }

  @Test
  void shouldReturnTrueWhenPhysicalTenantKeepsTheRootAdminOfAPartialInitialization() {
    // given — "tenanta" declares an initialization that does not override the root admin
    final var tenantARoleServices = mock(RoleServices.class);
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.security.initialization.default-roles.admin.users[0]", "demo")
            .withProperty(
                "camunda.physical-tenants.tenanta.security.initialization.groups[0].group-id",
                "staff")
            .withProperty(
                "camunda.physical-tenants.tenanta.security.initialization.groups[0].name", "Staff");
    final var adapter = adapterForTenantA(tenantARoleServices, environment);

    // when
    final var exists = adapter.adminUserExists();

    // then
    assertThat(exists).isTrue();
    verifyNoInteractions(tenantARoleServices);
  }

  @Test
  void shouldReturnTrueWhenAConfiguredGroupHasTheAdminRole() {
    // given
    final var tenantARoleServices = mock(RoleServices.class);
    final var environment =
        new MockEnvironment()
            .withProperty(
                "camunda.physical-tenants.tenanta.security.initialization.groups[0].group-id",
                "admins")
            .withProperty(
                "camunda.physical-tenants.tenanta.security.initialization.groups[0].name", "Admins")
            .withProperty(
                "camunda.physical-tenants.tenanta.security.initialization.groups[0].roles[0]",
                ADMIN_ROLE_ID);
    final var adapter = adapterForTenantA(tenantARoleServices, environment);

    // when
    final var exists = adapter.adminUserExists();

    // then
    assertThat(exists).isTrue();
    verifyNoInteractions(tenantARoleServices);
  }

  @Test
  void shouldReturnFalseWhenNoConfiguredGroupHasTheAdminRole() {
    // given — the group declares no roles at all
    final var environment =
        new MockEnvironment()
            .withProperty(
                "camunda.physical-tenants.tenanta.security.initialization.groups[0].group-id",
                "staff")
            .withProperty(
                "camunda.physical-tenants.tenanta.security.initialization.groups[0].name", "Staff");
    final var adapter = adapterForTenantA(mock(RoleServices.class), environment);

    // when / then
    assertThat(adapter.adminUserExists()).isFalse();
  }

  @Test
  void shouldApplyTheDeclaredInitializationOfTheDefaultTenant() {
    // given — the root group has the admin role, the "default" tenant replaces it with one that
    // has not
    final var root = "camunda.security.initialization.groups[0].";
    final var defaultTenant = "camunda.physical-tenants.default.security.initialization.groups[0].";
    final var environment =
        new MockEnvironment()
            .withProperty(root + "group-id", "admins")
            .withProperty(root + "name", "Admins")
            .withProperty(root + "roles[0]", ADMIN_ROLE_ID)
            .withProperty(defaultTenant + "group-id", "staff")
            .withProperty(defaultTenant + "name", "Staff");
    final var rootInitialization =
        Binder.get(environment)
            .bind("camunda.security.initialization", InitializationConfiguration.class)
            .get();
    final var adapter =
        new AdminUserPresenceAdapter(
            DefaultServiceRegistry.of(b -> b.roleServices("default", roleServices)),
            rootInitialization,
            environment);

    // when / then
    assertThat(adapter.adminUserExists()).isFalse();
    verify(roleServices).hasMembers(eq(ADMIN_ROLE_ID), any(CamundaAuthentication.class));
  }

  /** The adapter, with the current request bound to "tenanta". */
  private AdminUserPresenceAdapter adapterForTenantA(
      final RoleServices tenantARoleServices, final MockEnvironment environment) {
    final var request = new MockHttpServletRequest();
    PhysicalTenantContext.setPhysicalTenantId(request, "tenanta");
    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    return new AdminUserPresenceAdapter(
        DefaultServiceRegistry.of(
            b ->
                b.roleServices("default", roleServices)
                    .roleServices("tenanta", tenantARoleServices)),
        initializationConfiguration,
        environment);
  }
}
