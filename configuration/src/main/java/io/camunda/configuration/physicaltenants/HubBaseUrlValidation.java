/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationException;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Map;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * A hub-managed physical tenant must be able to reach Hub, so the cluster needs a {@code
 * camunda.hub.base-url}. A base URL that is set must be an absolute http or https URL with no query
 * and no fragment, whether or not a physical tenant is hub-managed, as the fan-out client is built
 * from it. The base URL cannot be set per physical tenant, so every tenant carries the one of the
 * root.
 */
@NullMarked
final class HubBaseUrlValidation implements CrossTenantValidation {

  @Override
  public void validate(final Map<String, Camunda> resolvedByTenant) {
    if (resolvedByTenant.isEmpty()) {
      return;
    }
    final var baseUrl = resolvedByTenant.values().iterator().next().getHub().getBaseUrl();
    if (baseUrl != null && !baseUrl.isBlank()) {
      if (!isHttpUrl(baseUrl)) {
        throw new UnifiedConfigurationException(
            "Expected 'camunda.hub.base-url' to be an absolute http or https URL with no query and no fragment, but it is '%s'."
                .formatted(baseUrl));
      }
      return;
    }
    final var managedTenantIds =
        resolvedByTenant.entrySet().stream()
            .filter(entry -> entry.getValue().getHub().isManaged())
            .map(Map.Entry::getKey)
            .sorted()
            .toList();
    if (!managedTenantIds.isEmpty()) {
      throw new UnifiedConfigurationException(
          "Expected 'camunda.hub.base-url' to be set, as the physical tenants %s set 'hub.managed: true', but it is not set."
              .formatted(managedTenantIds));
    }
  }

  private static boolean isHttpUrl(final String baseUrl) {
    final @Nullable URI uri;
    try {
      uri = new URI(baseUrl);
    } catch (final URISyntaxException e) {
      return false;
    }
    final var scheme = uri.getScheme();
    return uri.getHost() != null
        && uri.getRawQuery() == null
        && uri.getRawFragment() == null
        && ("https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme));
  }
}
