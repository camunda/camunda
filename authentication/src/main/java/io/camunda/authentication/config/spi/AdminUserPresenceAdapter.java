/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config.spi;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;

import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.api.model.authz.DefaultRole;
import io.camunda.security.api.model.config.initialization.InitializationConfiguration;
import io.camunda.security.core.port.out.AdminUserPresencePort;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.spring.utils.PhysicalTenantConfigUtil;
import io.camunda.spring.utils.PhysicalTenantContext;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/**
 * Host-supplied {@link AdminUserPresencePort}. Mirrors the presence check formerly performed by the
 * host {@code AdminUserCheckFilter}: an admin is considered provisioned when either the configured
 * admin role carries a non-empty member list of any type (users, groups, clients, mapping rules) in
 * the initialization config, or the admin role has at least one member of any type in the live
 * store. This matches the rule the initial admin setup endpoint enforces, so the UI is never
 * redirected to a setup page that would reject the request.
 *
 * <p>Errors raised while consulting the live store (e.g. secondary storage outage) are logged and
 * answered as {@code true} so the library's setup-redirect filter does not block traffic during
 * transient failures, matching the existing {@code AdminUserCheckFilter} behavior.
 */
public class AdminUserPresenceAdapter implements AdminUserPresencePort {

  private static final Logger LOG = LoggerFactory.getLogger(AdminUserPresenceAdapter.class);
  private static final String ADMIN_ROLE_ID = DefaultRole.ADMIN.getId();
  private static final String PT_INITIALIZATION_TEMPLATE =
      "camunda.physical-tenants.%s.security.initialization";

  private final ServiceRegistry serviceRegistry;
  private final InitializationConfiguration initializationConfiguration;
  private final Set<String> physicalTenantsWithConfiguredAdmin;

  public AdminUserPresenceAdapter(
      final ServiceRegistry serviceRegistry,
      final InitializationConfiguration initializationConfiguration,
      final Environment environment) {
    this.serviceRegistry = serviceRegistry;
    this.initializationConfiguration = initializationConfiguration;
    final var binder = Binder.get(environment);
    physicalTenantsWithConfiguredAdmin =
        PhysicalTenantConfigUtil.discover(environment).stream()
            .filter(
                id ->
                    binder
                        .bind(
                            PT_INITIALIZATION_TEMPLATE.formatted(id),
                            InitializationConfiguration.class)
                        .map(AdminUserPresenceAdapter::configuresAdmin)
                        .orElse(false))
            .collect(Collectors.toUnmodifiableSet());
  }

  @Override
  public boolean adminUserExists() {
    final var physicalTenantId = PhysicalTenantContext.current();
    // The root initialization seeds only the default tenant; the others never inherit it.
    final var hasConfiguredAdminUser =
        DEFAULT_PHYSICAL_TENANT_ID.equals(physicalTenantId)
            ? configuresAdmin(initializationConfiguration)
            : physicalTenantsWithConfiguredAdmin.contains(physicalTenantId);
    if (hasConfiguredAdminUser) {
      return true;
    }

    try {
      return serviceRegistry
          .roleServices(physicalTenantId)
          .hasMembers(ADMIN_ROLE_ID, CamundaAuthentication.anonymous());
    } catch (final RuntimeException ex) {
      LOG.error(
          "Error while searching for admin role members. This might indicate that secondary storage is down.",
          ex);
      // Mirror AdminUserCheckFilter: do not block traffic on transient errors.
      return true;
    }
  }

  private static boolean configuresAdmin(final InitializationConfiguration initialization) {
    return initialization.getDefaultRoles().getOrDefault(ADMIN_ROLE_ID, Map.of()).values().stream()
        .anyMatch(members -> !members.isEmpty());
  }
}
