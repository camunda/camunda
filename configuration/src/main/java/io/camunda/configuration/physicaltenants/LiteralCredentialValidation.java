/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.physicaltenants;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.configuration.ConfigurationValues;
import io.camunda.configuration.SecretReferenceProperties;
import io.camunda.configuration.UnifiedConfigurationException;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.Environment;

/**
 * Reports each credential that holds a literal value instead of a secret reference, and fails
 * startup instead when {@code camunda.secrets.reject-literal-credentials} is set. Only credentials
 * that accept a reference are checked: those of the root configuration, those that each declared
 * tenant sets itself, and those set in a legacy property, which is never resolved.
 */
@NullMarked
final class LiteralCredentialValidation {

  /**
   * Legacy properties that a credential falls back to when its own property isn't set, or that must
   * match it. A credential in a legacy property is never resolved from the configuration secrets
   * store.
   */
  static final List<String> LEGACY_CREDENTIALS =
      List.of(
          "zeebe.broker.data.backup.s3.accessKey",
          "camunda.data.backup.s3.access-key",
          "zeebe.broker.data.backup.s3.secretKey",
          "camunda.data.backup.s3.secret-key",
          "zeebe.broker.data.backup.azure.accountKey",
          "camunda.data.backup.azure.account-key",
          "zeebe.broker.data.backup.azure.connectionString",
          "camunda.data.backup.azure.connection-string",
          "zeebe.broker.data.backup.azure.sasToken.value",
          "camunda.data.backup.azure.sas-token.value",
          "zeebe.broker.gateway.security.keyStore.password",
          "zeebe.gateway.security.keyStore.password",
          "zeebe.broker.network.security.keyStore.password",
          "zeebe.gateway.cluster.security.keyStore.password",
          "zeebe.broker.exporters.camundaexporter.args.notifier.m2mClientSecret",
          "camunda.database.password",
          "camunda.operate.elasticsearch.password",
          "camunda.operate.opensearch.password",
          "camunda.tasklist.elasticsearch.password",
          "camunda.tasklist.opensearch.password",
          "zeebe.broker.exporters.camundaexporter.args.connect.password");

  /** The legacy connection string of a document store, by store id. */
  static final Pattern LEGACY_DOCUMENT_STORE_CREDENTIAL =
      Pattern.compile("DOCUMENT_STORE_[^_]+_CONNECTION_STRING");

  private static final Logger LOG = LoggerFactory.getLogger(LiteralCredentialValidation.class);

  private LiteralCredentialValidation() {}

  /**
   * @param root the root configuration, which is the default tenant's unless that is declared
   * @param resolved the configuration of every physical tenant, by id
   */
  static void validate(
      final Environment environment,
      final Camunda root,
      final Map<String, Camunda> resolved,
      final boolean rejectLiteralCredentials) {
    final var binder = Binder.get(environment);
    final Set<String> literals = new LinkedHashSet<>();
    final List<String> legacy = legacyCredentials(environment);
    collect(root, root, Camunda.PREFIX, PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, literals);
    resolved.forEach(
        (physicalTenantId, camunda) -> {
          if (camunda != root) {
            final var prefix =
                PhysicalTenantResolver.PHYSICAL_TENANTS_PREFIX + "." + physicalTenantId;
            final var own =
                binder.bind(prefix, Bindable.ofInstance(new Camunda())).orElseGet(Camunda::new);
            collect(own, camunda, prefix, physicalTenantId, literals);
            // A tenant can mark an inherited argument as a credential without overriding its value.
            own.getData()
                .getExporters()
                .forEach(
                    (id, exporter) -> {
                      if (exporter.getCredentialArguments() == null) {
                        return;
                      }
                      final var effective = camunda.getData().getExporters().get(id);
                      if (effective != null) {
                        ConfigurationValues.walk(
                            effective,
                            (path, field, value) -> {
                              final var property = "data.exporters." + id + "." + path;
                              if (SecretReferenceProperties.isCredential(camunda, property)
                                  && !literals.contains(prefix + "." + property)
                                  && !value.isBlank()
                                  && !ConfigurationSecretReference.isReference(value)) {
                                literals.add(Camunda.PREFIX + "." + property);
                              }
                              return value;
                            });
                      }
                    });
          }
        });
    if (literals.isEmpty() && legacy.isEmpty()) {
      return;
    }
    if (rejectLiteralCredentials) {
      throw new UnifiedConfigurationException(
          "Credentials must refer to a configuration secret as %s<name>, since camunda.secrets.reject-literal-credentials is set, but these hold a literal value or are legacy properties: %s"
              .formatted(
                  ConfigurationSecretReference.PREFIX,
                  String.join(
                      ", ",
                      Stream.concat(
                              literals.stream(),
                              legacy.stream().map(property -> property + " (a legacy property)"))
                          .toList())));
    }
    literals.forEach(
        property ->
            LOG.warn(
                "{} holds a literal credential; put it in the configuration secrets store and refer to it as {}<name>",
                property,
                ConfigurationSecretReference.PREFIX));
    legacy.forEach(
        property ->
            LOG.warn(
                "Legacy property {} holds a credential, which is never resolved from the configuration secrets store; set the property that replaces it instead, as {}<name>",
                property,
                ConfigurationSecretReference.PREFIX));
  }

  /**
   * @param own the properties to check
   * @param resolved the tenant's resolved configuration, to look up each exporter's class
   */
  private static void collect(
      final Camunda own,
      final Camunda resolved,
      final String prefix,
      final String physicalTenantId,
      final Set<String> literals) {
    ConfigurationValues.walk(
        own,
        (property, field, value) -> {
          if ((field != null
                      && SecretReferenceProperties.acceptsReference(field)
                      && SecretReferenceProperties.isCredential(field)
                  || SecretReferenceProperties.isCredential(resolved, property))
              && PhysicalTenantResolver.isReadFromTenant(physicalTenantId, property)
              && !value.isBlank()
              && !ConfigurationSecretReference.isReference(value)) {
            literals.add(prefix + "." + property);
          }
          return value;
        });
  }

  /** Returns the legacy credential properties that are set, as they are written. */
  private static List<String> legacyCredentials(final Environment environment) {
    final var documentStores =
        propertyNames(environment)
            .filter(name -> LEGACY_DOCUMENT_STORE_CREDENTIAL.matcher(name).matches())
            .filter(name -> isSet(environment, name))
            .distinct()
            .sorted();
    final var properties =
        LEGACY_CREDENTIALS.stream()
            .flatMap(
                property ->
                    Stream.of(property, kebab(property))
                        .distinct()
                        .filter(key -> isSet(environment, key))
                        .limit(1));
    return Stream.concat(properties, documentStores).toList();
  }

  private static Stream<String> propertyNames(final Environment environment) {
    if (!(environment instanceof final ConfigurableEnvironment configurable)) {
      return Stream.empty();
    }
    return configurable.getPropertySources().stream()
        .filter(EnumerablePropertySource.class::isInstance)
        .flatMap(
            source -> Arrays.stream(((EnumerablePropertySource<?>) source).getPropertyNames()));
  }

  private static boolean isSet(final Environment environment, final String key) {
    try {
      final var value = environment.getProperty(key);
      return value != null && !value.isBlank();
    } catch (final IllegalArgumentException unresolvablePlaceholder) {
      return true;
    }
  }

  private static String kebab(final String property) {
    return property.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase();
  }
}
