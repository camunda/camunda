/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.exporter;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.ConfigurationValues;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.data.Exporter;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Checks literal credentials declared via {@code @CredentialArguments}. Configuration validation
 * already covers {@code credential-arguments}.
 *
 * <p>Report inherited literals once at the root, not once per tenant.
 */
@NullMarked
public final class DeclaredCredentialArguments {

  private static final Logger LOG = LoggerFactory.getLogger(DeclaredCredentialArguments.class);
  private static final String PHYSICAL_TENANTS = Camunda.PREFIX + ".physical-tenants.";

  private DeclaredCredentialArguments() {}

  /**
   * @param rootExporters root exporter settings before secret resolution
   * @param ownExporters tenant overrides before secret resolution
   * @param configurations resolved tenant configurations
   * @param declared credential paths from {@code @CredentialArguments}, by tenant and exporter
   */
  public static void validate(
      final Map<String, Exporter> rootExporters,
      final Map<String, Map<String, Exporter>> ownExporters,
      final Map<String, Camunda> configurations,
      final Map<String, Map<String, Optional<Set<String>>>> declared,
      final boolean rejectLiteralCredentials) {
    final Set<String> literals = new LinkedHashSet<>();
    declared.forEach(
        (physicalTenantId, exporters) -> {
          final var configuration = configurations.get(physicalTenantId);
          if (configuration == null) {
            return;
          }
          exporters.forEach(
              (exporterId, arguments) ->
                  arguments.ifPresent(
                      paths ->
                          collect(
                              physicalTenantId,
                              exporterId,
                              paths,
                              configuration.getData().getExporters().get(exporterId),
                              ownExporters.getOrDefault(physicalTenantId, Map.of()).get(exporterId),
                              rootExporters.get(exporterId),
                              literals)));
        });
    if (literals.isEmpty()) {
      return;
    }
    if (rejectLiteralCredentials) {
      throw new UnifiedConfigurationException(
          "Credentials must refer to a configuration secret as %s<name>, since camunda.secrets.reject-literal-credentials is set, but these hold a literal value: %s"
              .formatted(ConfigurationSecretReference.PREFIX, String.join(", ", literals)));
    }
    literals.forEach(
        property ->
            LOG.warn(
                "{} holds a literal credential; put it in the configuration secrets store and refer to it as {}<name>",
                property,
                ConfigurationSecretReference.PREFIX));
  }

  private static void collect(
      final String physicalTenantId,
      final String exporterId,
      final Set<String> paths,
      final @Nullable Exporter resolved,
      final @Nullable Exporter own,
      final @Nullable Exporter root,
      final Set<String> literals) {
    if (resolved == null || resolved.getArgs() == null) {
      return;
    }
    final List<String> listed =
        resolved.getCredentialArguments() == null ? List.of() : resolved.getCredentialArguments();
    final var ownArguments = literalArguments(own);
    final var rootArguments = literalArguments(root);
    ConfigurationValues.walk(
        resolved,
        (path, field, value) -> {
          if (!path.startsWith("args.")) {
            return value;
          }
          final var argument = path.substring("args.".length());
          if (!paths.contains(argument) || listed.contains(argument)) {
            return value;
          }
          final var property = "data.exporters.%s.%s".formatted(exporterId, path);
          if (ownArguments.containsKey(path)
              && PhysicalTenantResolver.isReadFromTenant(physicalTenantId, property)) {
            if (ownArguments.get(path)) {
              literals.add(PHYSICAL_TENANTS + physicalTenantId + "." + property);
            }
          } else if (rootArguments.getOrDefault(path, false)) {
            literals.add(Camunda.PREFIX + "." + property);
          }
          return value;
        });
  }

  /** A dotted key and a nested argument can have the same path. Check both before resolution. */
  private static Map<String, Boolean> literalArguments(final @Nullable Exporter exporter) {
    if (exporter == null) {
      return Map.of();
    }
    final Map<String, Boolean> literals = new HashMap<>();
    ConfigurationValues.walk(
        exporter,
        (path, field, value) -> {
          if (path.startsWith("args.")) {
            final var literal =
                !value.isBlank() && !ConfigurationSecretReference.isReference(value);
            literals.merge(path, literal, Boolean::logicalOr);
          }
          return value;
        });
    return literals;
  }
}
