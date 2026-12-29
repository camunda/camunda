/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.ConfigurationValues;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStore;
import io.camunda.secretstore.SecretStoreException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Resolves the secret references of one tenant's configuration and writes the values in place. */
final class ConfigurationSecretResolver {

  private ConfigurationSecretResolver() {}

  /**
   * Replaces every reference in the given configuration with its value. A property that is only
   * read from the root configuration is resolved from the default tenant's store, like the root.
   *
   * @param sanitization records each resolved value for masking
   * @return the references that were resolved, by property
   * @throws IllegalStateException naming the tenant, the property and the reference (but not the
   *     value) when a reference can't be resolved
   */
  static TenantReferences resolveInPlace(
      final String physicalTenantId,
      final Object configuration,
      final Optional<SecretStore> store,
      final Optional<SecretStore> defaultStore,
      final ConfigurationSanitization sanitization) {
    return resolveInPlace(physicalTenantId, configuration, "", store, defaultStore, sanitization);
  }

  /**
   * Like {@link #resolveInPlace(String, Object, Optional, Optional, ConfigurationSanitization)},
   * for a configuration object bound under the given property prefix (relative to {@code
   * camunda.}), such as {@code security.}.
   */
  static TenantReferences resolveInPlace(
      final String physicalTenantId,
      final Object configuration,
      final String prefix,
      final Optional<SecretStore> store,
      final Optional<SecretStore> defaultStore,
      final ConfigurationSanitization sanitization) {
    final Map<String, ConfigurationSecretReference> references = new LinkedHashMap<>();
    final Map<String, ConfigurationSecretReference> rootReferences = new LinkedHashMap<>();
    final Set<String> exporterProperties = new HashSet<>();
    ConfigurationValues.walk(
        configuration,
        (relative, field, value) -> {
          final var property = prefix + relative;
          // A dotted key and a nested argument can have the same property path. Resolution and
          // refresh both use that path, so neither can tell which argument to update.
          if (property.startsWith("data.exporters.")
              && !exporterProperties.add(property)
              && (ConfigurationSecretReference.isReference(value)
                  || references.containsKey(property)
                  || rootReferences.containsKey(property))) {
            throw new IllegalStateException(
                "Physical tenant '%s' has an ambiguous exporter argument '%s': a secret reference must identify a single argument"
                    .formatted(physicalTenantId, property));
          }
          ConfigurationSecretReference.parse(value)
              .ifPresent(
                  reference ->
                      (PhysicalTenantResolver.isReadFromTenant(physicalTenantId, property)
                              ? references
                              : rootReferences)
                          .put(property, reference));
          return value;
        });
    if (references.isEmpty() && rootReferences.isEmpty()) {
      return new TenantReferences(references, rootReferences);
    }

    final Map<String, String> values = new HashMap<>();
    final List<String> failures = new ArrayList<>();
    resolve(physicalTenantId, store, references, values, failures);
    resolve(physicalTenantId, defaultStore, rootReferences, values, failures);
    if (!failures.isEmpty()) {
      throw new IllegalStateException(
          "Physical tenant '%s' can't resolve the secret references in its configuration: %s"
              .formatted(physicalTenantId, String.join("; ", failures)));
    }

    sanitization.registerResolvedValues(values.values());
    ConfigurationValues.walk(
        configuration, (relative, field, value) -> values.getOrDefault(prefix + relative, value));
    return new TenantReferences(references, rootReferences);
  }

  private static void resolve(
      final String physicalTenantId,
      final Optional<SecretStore> store,
      final Map<String, ConfigurationSecretReference> references,
      final Map<String, String> values,
      final List<String> failures) {
    if (references.isEmpty()) {
      return;
    }
    final var names =
        references.values().stream()
            .map(ConfigurationSecretReference::name)
            .collect(Collectors.toCollection(HashSet::new));
    final var results = read(physicalTenantId, store, names, references);
    references.forEach(
        (property, reference) -> {
          switch (results.get(reference.name())) {
            case final Resolved resolved when resolved.value().isBlank() ->
                failures.add("%s for %s (blank value)".formatted(reference, property));
            case final Resolved resolved -> values.put(property, resolved.value());
            case final Failed failed ->
                failures.add("%s for %s (%s)".formatted(reference, property, failed.code()));
            case null -> failures.add("%s for %s (no result)".formatted(reference, property));
          }
        });
  }

  private static Map<String, SecretResolutionResult> read(
      final String physicalTenantId,
      final Optional<SecretStore> store,
      final Set<String> names,
      final Map<String, ConfigurationSecretReference> references) {
    final var configurationStore =
        store.orElseThrow(
            () ->
                new IllegalStateException(
                    "Physical tenant '%s' refers to secrets in %s, but has no configuration secrets store"
                        .formatted(physicalTenantId, references.keySet())));
    try {
      return configurationStore.resolve(names);
    } catch (final SecretStoreException e) {
      throw new IllegalStateException(
          "Physical tenant '%s' can't read its configuration secrets store to resolve %s"
              .formatted(physicalTenantId, references.keySet()),
          e);
    }
  }

  /**
   * The secret references of one tenant's configuration, by property.
   *
   * @param own the references in properties read from the tenant, resolved with its own store
   * @param fromRoot the references in properties only read from the root configuration, resolved
   *     with the store of the default tenant
   */
  record TenantReferences(
      Map<String, ConfigurationSecretReference> own,
      Map<String, ConfigurationSecretReference> fromRoot) {

    TenantReferences {
      own = Map.copyOf(own);
      fromRoot = Map.copyOf(fromRoot);
    }
  }
}
