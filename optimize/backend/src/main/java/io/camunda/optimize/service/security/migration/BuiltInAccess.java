/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import io.camunda.optimize.dto.optimize.access.RoleDto;
import io.camunda.optimize.dto.optimize.access.TenantDto;
import io.camunda.optimize.service.security.access.CslAccessStoreInitializer;

/**
 * The access every store has, whether or not the migration ran: the {@code admin} role and the
 * {@code <default>} tenant. The migration creates them exactly as the seed does, so whichever runs
 * first, the other finds them and keeps them.
 */
final class BuiltInAccess {

  static final String ADMIN_ROLE_ID = CslAccessStoreInitializer.ADMIN_ROLE_ID;
  static final String DEFAULT_TENANT_ID = "<default>";

  private BuiltInAccess() {}

  static RoleDto adminRole() {
    return new RoleDto(ADMIN_ROLE_ID, "Admin", null);
  }

  static TenantDto defaultTenant() {
    return new TenantDto(DEFAULT_TENANT_ID, "Default", null);
  }
}
