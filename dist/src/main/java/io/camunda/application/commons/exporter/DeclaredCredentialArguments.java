/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.exporter;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Reports each credential argument that an exporter declares itself, and that holds a literal value
 * instead of a secret reference, as the configuration reports the credentials it knows of: it
 * warns, or fails startup when {@code camunda.secrets.reject-literal-credentials} is set. The
 * arguments an exporter declares are only known once it's loaded; those the operator lists are
 * reported with the rest of the configuration, so they aren't reported again here.
 */
public final class DeclaredCredentialArguments {

  private static final Logger LOG = LoggerFactory.getLogger(DeclaredCredentialArguments.class);

  private DeclaredCredentialArguments() {}

  /**
   * @param configurations the resolved configuration of each tenant
   * @param declared the credential arguments each exporter of each tenant declares, if it says
   * @param referenced whether a property of a tenant held a secret reference, such as {@code
   *     data.exporters.custom.args.token}
   */
  public static void validate(
      final Map<String, Camunda> configurations,
      final Map<String, Map<String, Optional<Set<String>>>> declared,
      final BiPredicate<String, String> referenced,
      final boolean rejectLiteralCredentials) {
    final List<String> literals = new ArrayList<>();
    declared.forEach(
        (physicalTenantId, exporters) -> {
          final var configuration = configurations.get(physicalTenantId);
          if (configuration != null) {
            exporters.forEach(
                (exporterId, arguments) ->
                    arguments.ifPresent(
                        paths ->
                            literals.addAll(
                                literals(
                                    physicalTenantId,
                                    configuration,
                                    exporterId,
                                    paths,
                                    referenced))));
          }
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

  private static List<String> literals(
      final String physicalTenantId,
      final Camunda configuration,
      final String exporterId,
      final Set<String> paths,
      final BiPredicate<String, String> referenced) {
    final var exporter = configuration.getData().getExporters().get(exporterId);
    if (exporter == null || exporter.getArgs() == null) {
      return List.of();
    }
    final var listed =
        exporter.getCredentialArguments() == null
            ? List.<String>of()
            : exporter.getCredentialArguments();
    final List<String> literals = new ArrayList<>();
    paths.stream()
        .filter(path -> !listed.contains(path))
        .sorted()
        .forEach(
            path -> {
              final var property = "data.exporters.%s.args.%s".formatted(exporterId, path);
              if (valueAt(exporter.getArgs(), path) instanceof final String value
                  && !value.isBlank()
                  && !ConfigurationSecretReference.isReference(value)
                  && !referenced.test(physicalTenantId, property)
                  && PhysicalTenantResolver.isReadFromTenant(physicalTenantId, property)) {
                literals.add(prefix(physicalTenantId) + property);
              }
            });
    return literals;
  }

  private static String prefix(final String physicalTenantId) {
    return PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID.equals(physicalTenantId)
        ? Camunda.PREFIX + "."
        : "%s.physical-tenants.%s.".formatted(Camunda.PREFIX, physicalTenantId);
  }

  private static @Nullable Object valueAt(final Map<String, ?> args, final String path) {
    Object value = args;
    for (final var key : path.split("\\.")) {
      if (!(value instanceof final Map<?, ?> map)) {
        return null;
      }
      value = map.get(key);
    }
    return value;
  }
}
