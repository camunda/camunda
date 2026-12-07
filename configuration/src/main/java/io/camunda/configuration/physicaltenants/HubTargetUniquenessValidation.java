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
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;

/**
 * Two hub-managed physical tenants must not read the same target of Hub, or both would apply the
 * identity data Hub sends for one of them. A tenant that Hub does not manage reads no feed, so its
 * target is not checked.
 */
@NullMarked
final class HubTargetUniquenessValidation implements CrossTenantValidation {

  @Override
  public void validate(final Map<String, Camunda> resolvedByTenant) {
    final Map<String, Set<String>> tenantIdsByTarget = new LinkedHashMap<>();
    resolvedByTenant.forEach(
        (tenantId, camunda) -> {
          final var hub = camunda.getHub();
          if (hub.isManaged()) {
            tenantIdsByTarget
                .computeIfAbsent(hub.targetOf(tenantId), target -> new TreeSet<>())
                .add(tenantId);
          }
        });
    final var conflicts =
        tenantIdsByTarget.entrySet().stream()
            .filter(entry -> entry.getValue().size() > 1)
            .map(
                entry ->
                    "physical tenants %s share target '%s'"
                        .formatted(entry.getValue(), entry.getKey()))
            .collect(Collectors.joining("; "));
    if (!conflicts.isEmpty()) {
      throw new UnifiedConfigurationException(
          "Expected every hub-managed physical tenant to have its own 'hub.target', but %s."
              .formatted(conflicts));
    }
  }
}
