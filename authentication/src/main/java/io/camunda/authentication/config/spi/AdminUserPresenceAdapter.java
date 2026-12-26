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
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

/**
 * Host-supplied {@link AdminUserPresencePort}. Mirrors the presence check formerly performed by the
 * host {@code AdminUserCheckFilter}: an admin is considered provisioned when either the configured
 * admin role carries a non-empty member list of any type (users, groups, clients, mapping rules) in
 * the initialization config or a configured group has the admin role, or the admin role has at
 * least one member of any type in the live store. This matches the rule the initial admin setup
 * endpoint enforces, so the UI is never redirected to a setup page that would reject the request.
 *
 * <p>Errors raised while consulting the live store (e.g. secondary storage outage) are logged and
 * answered as {@code true} so the library's setup-redirect filter does not block traffic during
 * transient failures, matching the existing {@code AdminUserCheckFilter} behavior.
 */
public class AdminUserPresenceAdapter implements AdminUserPresencePort {

  private static final Logger LOG = LoggerFactory.getLogger(AdminUserPresenceAdapter.class);
  private static final String ADMIN_ROLE_ID = DefaultRole.ADMIN.getId();
  private static final String ROOT_INITIALIZATION = "camunda.security.initialization";
  private static final String PT_INITIALIZATION_TEMPLATE =
      "camunda.physical-tenants.%s.security.initialization";

  private final ServiceRegistry serviceRegistry;
  private final InitializationConfiguration initializationConfiguration;

  /** Whether an admin is configured, for each tenant that declares its own initialization. */
  private final Map<String, Boolean> configuredAdminByPhysicalTenant;

  public AdminUserPresenceAdapter(
      final ServiceRegistry serviceRegistry,
      final InitializationConfiguration initializationConfiguration,
      final Environment environment) {
    this.serviceRegistry = serviceRegistry;
    this.initializationConfiguration = initializationConfiguration;
    final var binder = Binder.get(environment);
    configuredAdminByPhysicalTenant =
        PhysicalTenantConfigUtil.discover(environment).stream()
            .filter(id -> declaresInitialization(binder, id))
            .collect(
                Collectors.toUnmodifiableMap(
                    Function.identity(), id -> configuresAdmin(binder, id)));
  }

  @Override
  public boolean adminUserExists() {
    final var physicalTenantId = PhysicalTenantContext.current();
    final var declaredAdmin = configuredAdminByPhysicalTenant.get(physicalTenantId);
    // The root initialization alone seeds only the default tenant.
    final var hasConfiguredAdminUser =
        declaredAdmin != null
            ? declaredAdmin
            : DEFAULT_PHYSICAL_TENANT_ID.equals(physicalTenantId)
                && configuresAdmin(initializationConfiguration);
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

  private static boolean declaresInitialization(
      final Binder binder, final String physicalTenantId) {
    return binder
        .bind(
            PT_INITIALIZATION_TEMPLATE.formatted(physicalTenantId),
            InitializationConfiguration.class)
        .isBound();
  }

  /**
   * A tenant that declares an initialization is seeded from it layered over the root one, as {@code
   * PhysicalTenantResolver} binds them, so an admin the tenant does not override comes from the
   * root.
   */
  private static boolean configuresAdmin(final Binder binder, final String physicalTenantId) {
    final var resolved = Bindable.ofInstance(new InitializationConfiguration());
    binder.bind(ROOT_INITIALIZATION, resolved);
    binder.bind(PT_INITIALIZATION_TEMPLATE.formatted(physicalTenantId), resolved);
    return configuresAdmin(resolved.getValue().get());
  }

  private static boolean configuresAdmin(final InitializationConfiguration initialization) {
    final var adminRole = initialization.getDefaultRoles().getOrDefault(ADMIN_ROLE_ID, Map.of());
    return adminRole.values().stream().anyMatch(members -> !members.isEmpty())
        || initialization.getGroups().stream()
            .anyMatch(group -> group.roles() != null && group.roles().contains(ADMIN_ROLE_ID));
  }
}
