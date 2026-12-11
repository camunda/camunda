/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import io.camunda.application.commons.exporter.RefreshableExporters.Check;
import io.camunda.search.connect.es.ElasticsearchConnector;
import io.camunda.search.connect.jackson.JacksonConfiguration;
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
import org.jspecify.annotations.NullMarked;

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

  /** Skips unsupported exporters and clients that use the node's AWS credentials. */
  public static Optional<Check> of(final ExporterCfg exporter) {
    final Map<String, ?> args = exporter.getArgs() == null ? Map.of() : exporter.getArgs();
    return switch (exporter.getClassName()) {
      case CAMUNDA_EXPORTER ->
          config(io.camunda.exporter.config.ExporterConfiguration.class, args)
                  .getConnect()
                  .isAwsEnabled()
              ? Optional.empty()
              : Optional.of(SearchExporterChecks::checkCamundaExporter);
      case ELASTICSEARCH_EXPORTER -> Optional.of(SearchExporterChecks::checkElasticsearchExporter);
      case OPENSEARCH_EXPORTER ->
          config(OpensearchExporterConfiguration.class, args).aws.isEnabled()
              ? Optional.empty()
              : Optional.of(SearchExporterChecks::checkOpensearchExporter);
      case null, default -> Optional.empty();
    };
  }

  /** The Camunda exporter needs to read the schema version, but not cluster health. */
  private static void checkCamundaExporter(final Map<String, ?> args) throws Exception {
    final var connect =
        config(io.camunda.exporter.config.ExporterConfiguration.class, args).getConnect();
    final var elasticsearch = connect.getTypeEnum().isElasticSearch();
    final var check =
        SearchConnectionCheck.readingSchemaVersion(elasticsearch, connect.getIndexPrefix(), false);
    final var objectMapper = new JacksonConfiguration(connect).createObjectMapper();
    try (final var plugins = new PluginRepository();
        final Closeable transport =
            elasticsearch
                ? new ElasticsearchConnector(connect, objectMapper, plugins)
                    .createClient()
                    ._transport()
                : OpensearchConnector.builder()
                    .configuration(connect)
                    .objectMapper(objectMapper)
                    .pluginRepository(plugins)
                    .build()
                    .createClient()
                    ._transport()) {
      check.check(transport);
    }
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

  private static void checkOpensearchExporter(final Map<String, ?> args) throws Exception {
    final var config = config(OpensearchExporterConfiguration.class, args);
    try (final var plugins = new PluginRepository();
        final var transport =
            new OpensearchClientFactory(config, plugins).createClient()._transport()) {
      SearchConnectionCheck.authenticating().check(transport);
    }
  }

  private static <T> T config(final Class<T> type, final Map<String, ?> args) {
    return ExporterConfiguration.fromArgs(type, Collections.unmodifiableMap(args));
  }
}
