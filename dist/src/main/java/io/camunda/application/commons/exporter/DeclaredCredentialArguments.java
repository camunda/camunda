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
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.data.Exporter;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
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
 * Reports each credential argument that an exporter declares itself, and that holds a literal value
 * instead of a secret reference, as the configuration reports the credentials it knows of: it
 * warns, or fails startup when {@code camunda.secrets.reject-literal-credentials} is set. The
 * arguments an exporter declares are only known once it's loaded; those the operator lists are
 * reported with the rest of the configuration, so they aren't reported again here.
 *
 * <p>Each literal is reported once, under the property that sets it: a tenant's own, or the root
 * configuration's for a value the tenant inherits.
 */
@NullMarked
public final class DeclaredCredentialArguments {

  private static final Logger LOG = LoggerFactory.getLogger(DeclaredCredentialArguments.class);
  private static final String PHYSICAL_TENANTS = Camunda.PREFIX + ".physical-tenants.";

  private DeclaredCredentialArguments() {}

  /**
   * @param rootExporters the exporters as the root configuration sets them, under {@code
   *     camunda.data.exporters}, before any reference is resolved
   * @param ownExporters the exporters as each tenant sets them, under {@code
   *     camunda.physical-tenants.<id>.data.exporters}, before any reference is resolved
   * @param configurations the resolved configuration of each tenant
   * @param declared the credential arguments each exporter of each tenant declares, if it says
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
    paths.stream()
        .filter(path -> !listed.contains(path))
        .sorted()
        .forEach(
            path -> {
              if (valueAt(resolved, path) == null) {
                // the tenant runs the exporter without this argument
                return;
              }
              final var property = "data.exporters.%s.args.%s".formatted(exporterId, path);
              final var ownValue = valueAt(own, path);
              if (ownValue != null
                  && PhysicalTenantResolver.isReadFromTenant(physicalTenantId, property)) {
                if (isLiteral(ownValue)) {
                  literals.add(PHYSICAL_TENANTS + physicalTenantId + "." + property);
                }
              } else if (isLiteral(valueAt(root, path))) {
                literals.add(Camunda.PREFIX + "." + property);
              }
            });
  }

  private static boolean isLiteral(final @Nullable Object value) {
    return value instanceof final String text
        && !text.isBlank()
        && !ConfigurationSecretReference.isReference(text);
  }

  private static @Nullable Object valueAt(final @Nullable Exporter exporter, final String path) {
    Object value = exporter == null ? null : exporter.getArgs();
    for (final var key : path.split("\\.")) {
      if (!(value instanceof final Map<?, ?> map)) {
        return null;
      }
      value = map.get(key);
    }
    return value;
  }
}
