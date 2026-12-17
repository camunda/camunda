/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import io.camunda.application.commons.exporter.RefreshableExporters.Check;
import io.camunda.search.connect.configuration.ConnectConfiguration;
import io.camunda.search.connect.es.ElasticsearchConnector;
import io.camunda.search.connect.os.OpensearchConnector;
import io.camunda.search.connect.plugin.PluginRepository;
import io.camunda.zeebe.broker.exporter.context.ExporterConfiguration;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import io.camunda.zeebe.exporter.ElasticsearchClientFactory;
import io.camunda.zeebe.exporter.ElasticsearchExporterConfiguration;
import io.camunda.zeebe.exporter.opensearch.OpensearchClientFactory;
import io.camunda.zeebe.exporter.opensearch.OpensearchExporterConfiguration;
import java.io.Closeable;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;

/**
 * Validates new Elasticsearch or OpenSearch credentials using the same client configuration as the
 * exporter.
 */
@NullMarked
public final class SearchExporterChecks {

  private static final String CAMUNDA_EXPORTER = "io.camunda.exporter.CamundaExporter";
  private static final String ELASTICSEARCH_EXPORTER =
      "io.camunda.zeebe.exporter.ElasticsearchExporter";
  private static final String OPENSEARCH_EXPORTER =
      "io.camunda.zeebe.exporter.opensearch.OpensearchExporter";

  private SearchExporterChecks() {}

  public static Optional<Check> of(final ExporterCfg exporter) {
    return of(exporter, () -> DefaultCredentialsProvider.builder().build());
  }

  static Optional<Check> of(
      final ExporterCfg exporter, final Supplier<DefaultCredentialsProvider> credentials) {
    // The connector can fall back to basic authentication even when AWS is enabled.
    // Only changes to referenced usernames and passwords trigger a check.
    return switch (exporter.getClassName()) {
      case CAMUNDA_EXPORTER -> Optional.of(args -> checkCamundaExporter(args, credentials));
      case ELASTICSEARCH_EXPORTER -> Optional.of(SearchExporterChecks::checkElasticsearchExporter);
      case OPENSEARCH_EXPORTER -> Optional.of(args -> checkOpensearchExporter(args, credentials));
      case null, default -> Optional.empty();
    };
  }

  /** The Camunda exporter needs to read the schema version, but not cluster health. */
  private static void checkCamundaExporter(
      final Map<String, ?> args, final Supplier<DefaultCredentialsProvider> credentials)
      throws Exception {
    final var connect =
        config(io.camunda.exporter.config.ExporterConfiguration.class, args).getConnect();
    try (final var plugins = new PluginRepository();
        final var provider = connect.isAwsEnabled() ? credentials.get() : null;
        final var transport = camundaExporterTransport(connect, plugins, provider)) {
      SearchConnectionCheck.readingSchemaVersion(
              connect.getTypeEnum().isElasticSearch(), connect.getIndexPrefix(), false)
          .check(transport);
    }
  }

  private static Closeable camundaExporterTransport(
      final ConnectConfiguration connect,
      final PluginRepository plugins,
      final @Nullable AwsCredentialsProvider provider) {
    if (connect.getTypeEnum().isElasticSearch()) {
      return ElasticsearchConnector.builder()
          .configuration(connect)
          .pluginRepository(plugins)
          .build()
          .createClient()
          ._transport();
    }
    final var connector =
        OpensearchConnector.builder().configuration(connect).pluginRepository(plugins);
    if (provider != null) {
      connector.credentialsProvider(provider).awsTransportCredentials(provider);
    }
    return connector.build().createClient()._transport();
  }

  /** Check authentication only: the exporter may have write-only access to its indices. */
  private static void checkElasticsearchExporter(final Map<String, ?> args) throws Exception {
    final var config = config(ElasticsearchExporterConfiguration.class, args);
    try (final var plugins = new PluginRepository()) {
      plugins.load(config.getInterceptorPlugins());
      try (final var transport =
          ElasticsearchClientFactory.of(config, plugins.asRequestInterceptor())._transport()) {
        SearchConnectionCheck.authenticating().check(transport);
      }
    }
  }

  private static void checkOpensearchExporter(
      final Map<String, ?> args, final Supplier<DefaultCredentialsProvider> credentials)
      throws Exception {
    final var config = config(OpensearchExporterConfiguration.class, args);
    try (final var plugins = new PluginRepository();
        final var provider = config.aws.isEnabled() ? credentials.get() : null;
        final var transport =
            (provider == null
                    ? new OpensearchClientFactory(config, plugins)
                    : new OpensearchClientFactory(
                        config, config.getObjectMapper(), provider, plugins))
                .createClient()
                ._transport()) {
      SearchConnectionCheck.authenticating().check(transport);
    }
  }

  private static <T> T config(final Class<T> type, final Map<String, ?> args) {
    return ExporterConfiguration.fromArgs(type, Collections.unmodifiableMap(args));
  }
}
