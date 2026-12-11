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
   * Arguments of the exporters that come with Camunda that accept a reference, by exporter class:
   * the password each connects with, and the username next to it, mapped to whether they hold a
   * credential.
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
   * Whether the given property is an argument of one of the configured exporters that accepts a
   * reference: a credential argument of an exporter that comes with Camunda, such as {@code
   * data.exporters.camundaexporter.args.connect.password}, or any argument of another exporter.
   */
  public static boolean acceptsReference(final Camunda camunda, final String property) {
    return exporterArgument(camunda, property)
        .map(ExporterArgument::acceptsReference)
        .orElse(false);
  }

  /**
   * Whether the given property is an argument of one of the configured exporters that holds a
   * credential: as marked here for an exporter that comes with Camunda, or as the operator lists
   * for another exporter. The arguments another exporter declares itself are only known once it's
   * loaded.
   */
  public static boolean isCredential(final Camunda camunda, final String property) {
    return exporterArgument(camunda, property).map(ExporterArgument::isCredential).orElse(false);
  }

  /**
   * The credential arguments of the given exporter class that accept a reference, such as {@code
   * connect.password}, each mapped to whether it holds a credential; empty for an exporter that
   * doesn't come with Camunda, any of whose arguments accept one.
   */
  public static Map<String, Boolean> exporterArguments(final @Nullable String className) {
    return className == null ? Map.of() : EXPORTER_ARGUMENTS.getOrDefault(className, Map.of());
  }

  private static Optional<ExporterArgument> exporterArgument(
      final Camunda camunda, final String property) {
    if (!property.startsWith(EXPORTERS)) {
      return Optional.empty();
    }
    for (final var exporter : camunda.getData().getExporters().entrySet()) {
      final var prefix = EXPORTERS + exporter.getKey() + ARGUMENTS;
      if (property.startsWith(prefix)) {
        final var listed = exporter.getValue().getCredentialArguments();
        return Optional.of(
            new ExporterArgument(
                property.substring(prefix.length()),
                exporterArguments(exporter.getValue().getClassName()),
                listed == null ? List.of() : listed));
      }
    }
    return Optional.empty();
  }

  private static boolean listed(final Map<Class<?>, Set<String>> fields, final Field field) {
    return fields.getOrDefault(field.getDeclaringClass(), Set.of()).contains(field.getName());
  }

  /**
   * An argument of a configured exporter.
   *
   * @param path the argument's path in the exporter's arguments, such as {@code connect.password}
   * @param marked the arguments of the exporter that accept a reference, if it comes with Camunda
   * @param listed the credential arguments the operator lists for another exporter
   */
  private record ExporterArgument(String path, Map<String, Boolean> marked, List<String> listed) {

    private boolean acceptsReference() {
      return marked.isEmpty() || marked.containsKey(path);
    }

    private boolean isCredential() {
      return marked.isEmpty() ? listed.contains(path) : marked.getOrDefault(path, false);
    }
  }
}
