/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.exporter;

import static io.camunda.configuration.SecretReferenceProperties.normalizeExporterArgument;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.ConfigurationValues;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.data.Exporter;
import io.camunda.configuration.physicaltenants.PhysicalTenantResolver;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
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

  /**
   * Actuator reports the root configuration even when a tenant overrides the exporter's arguments.
   * The broker configuration can also contain legacy arguments that aren't in the unified
   * configuration.
   */
  public static Set<String> valuesToMask(
      final Set<String> paths,
      final @Nullable Exporter root,
      final @Nullable Exporter resolved,
      final @Nullable ExporterCfg broker) {
    if (paths.isEmpty()) {
      return Set.of();
    }
    final var declared = declaredKeys(paths);
    final Set<String> values = new HashSet<>();
    collectValues(root, declared, values);
    if (resolved != root) {
      collectValues(resolved, declared, values);
    }
    collectValues(broker, declared, values);
    return values;
  }

  private static void collectValues(
      final @Nullable Object exporter, final Set<String> declared, final Set<String> values) {
    if (exporter != null) {
      ConfigurationValues.walk(
          exporter,
          (path, field, value) -> {
            if (declared.contains(normalizeExporterArgument(path))) {
              values.add(value);
            }
            return value;
          });
    }
  }

  private static Set<String> declaredKeys(final Set<String> paths) {
    final Set<String> declared = new HashSet<>();
    paths.forEach(path -> declared.add(normalizeExporterArgument("args." + path)));
    return declared;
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
    final var declared = declaredKeys(paths);
    final var listed = resolved.getCredentialArguments();
    if (listed != null) {
      listed.forEach(path -> declared.remove(normalizeExporterArgument("args." + path)));
    }
    if (declared.isEmpty()) {
      return;
    }
    final var prefix = "data.exporters." + exporterId + ".";
    final var ownArguments = arguments(own);
    final var rootArguments = arguments(root);
    ConfigurationValues.walk(
        resolved,
        (path, field, value) -> {
          final var key = normalizeExporterArgument(path);
          if (!declared.contains(key)) {
            return value;
          }
          final var tenantArgument = ownArguments.get(key);
          if (tenantArgument != null
              && PhysicalTenantResolver.isReadFromTenant(
                  physicalTenantId, prefix + tenantArgument.path())) {
            if (tenantArgument.literal()) {
              literals.add(
                  PHYSICAL_TENANTS + physicalTenantId + "." + prefix + tenantArgument.path());
            }
          } else {
            final var rootArgument = rootArguments.get(key);
            if (rootArgument != null && rootArgument.literal()) {
              literals.add(Camunda.PREFIX + "." + prefix + rootArgument.path());
            }
          }
          return value;
        });
  }

  /** Keep the original spelling for reporting, even when a merger normalized the key. */
  private static Map<String, Argument> arguments(final @Nullable Exporter exporter) {
    if (exporter == null) {
      return Map.of();
    }
    final Map<String, Argument> arguments = new HashMap<>();
    ConfigurationValues.walk(
        exporter,
        (path, field, value) -> {
          if (path.startsWith("args.")) {
            final var literal =
                !value.isBlank() && !ConfigurationSecretReference.isReference(value);
            arguments.merge(
                normalizeExporterArgument(path),
                new Argument(path, literal),
                (first, second) -> first.literal() ? first : second);
          }
          return value;
        });
    return arguments;
  }

  private record Argument(String path, boolean literal) {}
}
