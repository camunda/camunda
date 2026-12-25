/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration;

import io.camunda.search.connect.configuration.ProxyConfiguration;
import io.camunda.security.api.model.config.KeystoreConfiguration;
import io.camunda.security.api.model.config.client.OutboundBasicConfiguration;
import io.camunda.security.api.model.config.client.OutboundOidcConfiguration;
import io.camunda.security.api.model.config.initialization.ConfiguredUser;
import io.camunda.security.api.model.config.oidc.OidcConfiguration;
import io.camunda.zeebe.exporter.support.ExporterConfigMergeSupport;
import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Identifies which configuration properties accept a secret reference, and which of those hold
 * credentials.
 */
@NullMarked
public final class SecretReferenceProperties {

  /** Credentials in classes that this module can't annotate. */
  static final Map<Class<?>, Set<String>> CREDENTIALS_OF_OTHER_MODULES =
      Map.of(
          OidcConfiguration.class, Set.of("clientSecret"),
          OutboundOidcConfiguration.class, Set.of("clientSecret"),
          OutboundBasicConfiguration.class, Set.of("password"),
          KeystoreConfiguration.class, Set.of("password", "keyPassword"),
          ConfiguredUser.class, Set.of("password"),
          ProxyConfiguration.class, Set.of("password"));

  /**
   * Properties in those classes that accept a reference: the credentials above, except for the OIDC
   * and outbound client ones (CSL builds OIDC client registrations and outbound clients from its
   * own binding of the configuration, so cannot accept a reference yet), and the usernames next to
   * them.
   */
  static final Map<Class<?>, Set<String>> REFERENCES_OF_OTHER_MODULES =
      Map.of(
          ConfiguredUser.class, Set.of("username", "password"),
          ProxyConfiguration.class, Set.of("username", "password"));

  /**
   * Built-in exporter arguments that accept secret references, grouped by class. A {@code true}
   * value marks a credential subject to literal validation.
   */
  static final Map<String, Map<String, Boolean>> EXPORTER_ARGUMENTS =
      Map.of(
          "io.camunda.exporter.CamundaExporter",
          Map.of("connect.username", false, "connect.password", true),
          "io.camunda.zeebe.exporter.ElasticsearchExporter",
          Map.of("authentication.username", false, "authentication.password", true),
          "io.camunda.zeebe.exporter.opensearch.OpensearchExporter",
          Map.of("authentication.username", false, "authentication.password", true));

  private static final String EXPORTERS = "data.exporters.";
  private static final String ARGUMENTS = ".args.";

  private SecretReferenceProperties() {}

  public static boolean acceptsReference(final Field field) {
    return field.isAnnotationPresent(AcceptsSecretReference.class)
        || listed(REFERENCES_OF_OTHER_MODULES, field);
  }

  public static boolean isCredential(final Field field) {
    final var mark = field.getAnnotation(AcceptsSecretReference.class);
    return mark != null ? mark.credential() : listed(CREDENTIALS_OF_OTHER_MODULES, field);
  }

  /**
   * Built-in exporters accept references only in listed arguments. Custom exporters accept them in
   * any string argument.
   */
  public static boolean acceptsReference(final Camunda camunda, final String property) {
    return exporterArgument(camunda, property)
        .map(ExporterArgument::acceptsReference)
        .orElse(false);
  }

  /**
   * Checks built-in credentials and explicit {@code credential-arguments}. The broker checks
   * {@code @CredentialArguments} after loading the exporter class.
   */
  public static boolean isCredential(final Camunda camunda, final String property) {
    return exporterArgument(camunda, property).map(ExporterArgument::isCredential).orElse(false);
  }

  /**
   * Returns the argument paths and credential flags from {@link #EXPORTER_ARGUMENTS}, or an empty
   * map for custom exporters.
   */
  public static Map<String, Boolean> exporterArguments(final @Nullable String className) {
    return className == null ? Map.of() : EXPORTER_ARGUMENTS.getOrDefault(className, Map.of());
  }

  private static Optional<ExporterArgument> exporterArgument(
      final Camunda camunda, final String property) {
    if (!property.startsWith(EXPORTERS)) {
      return Optional.empty();
    }
    // An exporter id can itself contain ".args.". Try the longest id first.
    for (int end = property.lastIndexOf(ARGUMENTS);
        end >= EXPORTERS.length();
        end = property.lastIndexOf(ARGUMENTS, end - 1)) {
      final var exporter =
          camunda.getData().getExporters().get(property.substring(EXPORTERS.length(), end));
      if (exporter != null) {
        final var listed = exporter.getCredentialArguments();
        return Optional.of(
            new ExporterArgument(
                property.substring(end + ARGUMENTS.length()),
                exporterArguments(exporter.getClassName()),
                listed == null ? List.of() : listed));
      }
    }
    return Optional.empty();
  }

  /**
   * Matches the broker's spelling of configuration properties. Only use this to compare argument
   * names, never to rewrite exporter IDs or keys in a custom exporter's arguments.
   */
  public static String normalizeExporterArgument(final String path) {
    return ExporterConfigMergeSupport.normalizeKey(path);
  }

  private static boolean listed(final Map<Class<?>, Set<String>> fields, final Field field) {
    return fields.getOrDefault(field.getDeclaringClass(), Set.of()).contains(field.getName());
  }

  /**
   * @param path relative argument path, e.g. {@code connect.password}
   * @param marked built-in argument paths and credential flags, empty for custom exporters
   * @param listed custom exporter's {@code credential-arguments}
   */
  private record ExporterArgument(String path, Map<String, Boolean> marked, List<String> listed) {

    private boolean acceptsReference() {
      return marked.isEmpty() || marked.containsKey(normalizeExporterArgument(path));
    }

    private boolean isCredential() {
      final var normalized = normalizeExporterArgument(path);
      return marked.isEmpty()
          ? listed.stream().anyMatch(name -> normalizeExporterArgument(name).equals(normalized))
          : marked.getOrDefault(normalized, false);
    }
  }
}
