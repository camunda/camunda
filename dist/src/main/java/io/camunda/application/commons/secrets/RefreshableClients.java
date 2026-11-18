/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import io.camunda.secretstore.refresh.RefreshableClient;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The clients of each physical tenant that take new configuration values while they run. */
public final class RefreshableClients {

  private static final Logger LOG = LoggerFactory.getLogger(RefreshableClients.class);

  private final Map<String, Map<RefreshableClient, Map<Path, String>>> byPhysicalTenant =
      new ConcurrentHashMap<>();

  /**
   * Registers a client of the given physical tenant, to be passed the new values of its properties.
   * Closing the returned registration stops this, so close it before closing the client.
   *
   * <p>The files the client reads are hashed here, to notice when they change, so register the
   * client as soon as it's built: a file that changes in between isn't noticed until it changes
   * again.
   *
   * @throws IllegalStateException if the client is already registered
   */
  public AutoCloseable register(final String physicalTenantId, final RefreshableClient client) {
    final var files =
        FileHashes.of(
            client.files(),
            Map.of(),
            (file, e) ->
                LOG.warn(
                    "Physical tenant '{}' failed to read {} for its {} client",
                    physicalTenantId,
                    file,
                    client.name(),
                    e));
    final var clients =
        byPhysicalTenant.computeIfAbsent(physicalTenantId, id -> new ConcurrentHashMap<>());
    if (clients.putIfAbsent(client, files) != null) {
      throw new IllegalStateException(
          "The %s client of physical tenant '%s' is already registered"
              .formatted(client.name(), physicalTenantId));
    }
    // by identity, so a registration closed twice doesn't remove the client registered again
    return () ->
        clients.computeIfPresent(
            client, (c, registered) -> registered == files ? null : registered);
  }

  /** Returns the clients of the given physical tenant, with the hash of each file they read. */
  public Map<RefreshableClient, Map<Path, String>> forPhysicalTenant(
      final String physicalTenantId) {
    return Map.copyOf(byPhysicalTenant.getOrDefault(physicalTenantId, Map.of()));
  }
}
