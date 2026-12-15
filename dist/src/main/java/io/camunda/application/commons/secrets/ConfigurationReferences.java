/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import io.camunda.application.commons.secrets.ConfigurationSecretResolver.TenantReferences;
import io.camunda.configuration.ConfigurationSecretReference;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The secret reference behind each resolved configuration property, per physical tenant, so that a
 * value can be read again after startup.
 */
public final class ConfigurationReferences {

  private final Map<String, TenantReferences> byPhysicalTenant = new ConcurrentHashMap<>();

  /**
   * Returns the references in properties read from the given physical tenant, which are read from
   * its own store, keyed by the property that held them, such as {@code
   * data.secondary-storage.elasticsearch.password}.
   */
  public Map<String, ConfigurationSecretReference> forPhysicalTenant(
      final String physicalTenantId) {
    final var references = byPhysicalTenant.get(physicalTenantId);
    return references == null ? Map.of() : references.own();
  }

  /**
   * Returns the references in properties that the given physical tenant only reads from the root
   * configuration, which are read from the store of the default physical tenant.
   */
  public Map<String, ConfigurationSecretReference> readFromRoot(final String physicalTenantId) {
    final var references = byPhysicalTenant.get(physicalTenantId);
    return references == null ? Map.of() : references.fromRoot();
  }

  void put(final String physicalTenantId, final TenantReferences references) {
    byPhysicalTenant.put(physicalTenantId, references);
  }

  void remove(final String physicalTenantId) {
    byPhysicalTenant.remove(physicalTenantId);
  }
}
