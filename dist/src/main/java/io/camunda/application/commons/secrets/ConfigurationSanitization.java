/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationValues;
import io.camunda.configuration.SecretReferenceProperties;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.beans.LegacyBrokerBasedProperties;
import java.util.Collection;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Identifies configuration values that Actuator should mask.
 *
 * <p>We match resolved secrets and text credentials by value because the same value can appear
 * under different names in several configuration beans. This intentionally masks unrelated strings
 * with identical content.
 *
 * <p>Until the broker loads a custom exporter, we can't tell which arguments it declares as
 * credentials, so we mask all string arguments. A standalone gateway never loads the exporter.
 */
public final class ConfigurationSanitization {

  private static final String LEGACY_BROKER = "zeebe.broker";
  // The unified root is also copied to the broker configuration, so match both namespaces.
  private static final String UNIFIED_ROOT = "";
  private static final String EXPORTERS = ".exporters.";

  private final Set<String> secretValues = ConcurrentHashMap.newKeySet();
  // Keep the original case-sensitive prefix for removal, and normalize only for Actuator.
  private final Map<String, String> unloadedPrefixes = new ConcurrentHashMap<>();

  public boolean shouldMask(final String key, final @Nullable Object value) {
    return value instanceof final String text
        && (secretValues.contains(text) || isUnloadedExporterArgument(key));
  }

  private boolean isUnloadedExporterArgument(final String key) {
    if (unloadedPrefixes.isEmpty()) {
      return false;
    }
    final var property = normalizeActuatorKey(key);
    return property.contains(EXPORTERS)
        && unloadedPrefixes.values().stream().anyMatch(property::contains);
  }

  void registerResolvedValues(final Collection<String> values) {
    secretValues.addAll(values);
  }

  void registerConfiguration(final Camunda root, final Map<String, Camunda> tenants) {
    collectCredentials(root, UNIFIED_ROOT);
    tenants.forEach(
        (tenantId, configuration) -> {
          if (configuration != root) {
            collectCredentials(configuration, tenantData(tenantId));
          }
        });
  }

  void registerLegacyExporters(final LegacyBrokerBasedProperties legacy) {
    legacy
        .getExporters()
        .forEach((id, exporter) -> trackExporter(LEGACY_BROKER, id, exporter.getClassName()));
  }

  public void registerLoadedExporter(
      final String tenantId, final String id, final Collection<String> credentialValues) {
    registerCredentials(credentialValues);
    // A legacy exporter with the same id can have different arguments. Keep those masked.
    unloadedPrefixes.remove(argumentPrefix(UNIFIED_ROOT, id));
    unloadedPrefixes.remove(argumentPrefix(tenantData(tenantId), id));
  }

  public void registerLoadedLegacyExporter(
      final String id, final Collection<String> credentialValues) {
    registerCredentials(credentialValues);
    unloadedPrefixes.remove(argumentPrefix(LEGACY_BROKER, id));
  }

  private void registerCredentials(final Collection<String> values) {
    values.stream().filter(value -> !value.isBlank()).forEach(secretValues::add);
  }

  private void collectCredentials(final Camunda configuration, final String binding) {
    configuration
        .getData()
        .getExporters()
        .forEach((id, exporter) -> trackExporter(binding, id, exporter.getClassName()));
    ConfigurationValues.walk(
        configuration,
        (property, field, value) -> {
          if (!value.isBlank()
              && (field != null && SecretReferenceProperties.isCredential(field)
                  || SecretReferenceProperties.isCredential(configuration, property))) {
            secretValues.add(value);
          }
          return value;
        });
  }

  // Actuator uses qualified property names, bracketed map keys and environment variable names.
  private static String normalizeActuatorKey(final String key) {
    return key.toLowerCase(Locale.ROOT).replace('_', '.').replace('[', '.').replace("]", "");
  }

  private static String tenantData(final String tenantId) {
    return "." + tenantId + ".data";
  }

  private static String argumentPrefix(final String binding, final String id) {
    return binding + EXPORTERS + id + ".args.";
  }

  private void trackExporter(
      final String binding, final String id, final @Nullable String className) {
    if (className == null
        && (BrokerBasedPropertiesOverride.CAMUNDA_EXPORTER_NAME.equals(id)
            || BrokerBasedPropertiesOverride.RDBMS_EXPORTER_NAME.equals(id))) {
      return;
    }
    if (SecretReferenceProperties.exporterArguments(className).isEmpty()) {
      final var prefix = argumentPrefix(binding, id);
      unloadedPrefixes.put(prefix, normalizeActuatorKey(prefix));
    }
  }
}
