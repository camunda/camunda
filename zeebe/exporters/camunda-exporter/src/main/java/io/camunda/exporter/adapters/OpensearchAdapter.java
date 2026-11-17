/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.adapters;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.CacheLoader;
import io.camunda.exporter.cache.ExporterEntityCacheProvider;
import io.camunda.exporter.cache.batchoperation.OpenSearchBatchOperationCacheLoader;
import io.camunda.exporter.cache.decision.OpenSearchDecisionRequirementsCacheLoader;
import io.camunda.exporter.cache.form.CachedFormEntity;
import io.camunda.exporter.cache.form.OpenSearchFormCacheLoader;
import io.camunda.exporter.cache.process.OpenSearchProcessCacheLoader;
import io.camunda.exporter.store.BatchRequest;
import io.camunda.exporter.store.OpensearchBatchRequest;
import io.camunda.exporter.utils.OpensearchScriptBuilder;
import io.camunda.search.connect.configuration.ConnectConfiguration;
import io.camunda.search.connect.os.OpensearchConnector;
import io.camunda.search.schema.SearchEngineClient;
import io.camunda.search.schema.opensearch.OpensearchEngineClient;
import io.camunda.zeebe.exporter.common.cache.batchoperation.CachedBatchOperationEntity;
import io.camunda.zeebe.exporter.common.cache.decisionRequirements.CachedDecisionRequirementsEntity;
import io.camunda.zeebe.exporter.common.cache.process.CachedProcessEntity;
import io.camunda.zeebe.exporter.common.extensionproperty.ExtensionPropertyConfiguration;
import java.io.IOException;
import org.opensearch.client.json.jackson.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchClient;

class OpensearchAdapter implements ClientAdapter {
  private final OpenSearchClient client;
  private final OpensearchEngineClient searchEngineClient;
  private final OpensearchExporterEntityCacheProvider entityCacheLoader;
  private final ObjectMapper objectMapper;
  private final boolean ownsClient;

  OpensearchAdapter(final ConnectConfiguration configuration) {
    this(new OpensearchConnector(configuration));
  }

  private OpensearchAdapter(final OpensearchConnector connector) {
    this(connector.createClient(), connector.objectMapper(), true);
  }

  /** Wraps a client owned by someone else; {@link #close()} leaves it open. */
  OpensearchAdapter(final OpenSearchClient client) {
    this(client, objectMapperOf(client), false);
  }

  private OpensearchAdapter(
      final OpenSearchClient client, final ObjectMapper objectMapper, final boolean ownsClient) {
    this.client = client;
    this.objectMapper = objectMapper;
    this.ownsClient = ownsClient;
    searchEngineClient = new OpensearchEngineClient(client, objectMapper);
    entityCacheLoader = new OpensearchExporterEntityCacheProvider(client);
  }

  // the transport belongs to the caller's client; we only read the mapper from it
  @SuppressWarnings("resource")
  private static ObjectMapper objectMapperOf(final OpenSearchClient client) {
    final var jsonpMapper = client._transport().jsonpMapper();
    if (jsonpMapper instanceof final JacksonJsonpMapper jackson) {
      return jackson.objectMapper();
    }
    throw new IllegalArgumentException(
        "Expected a client using JacksonJsonpMapper, but got " + jsonpMapper);
  }

  @Override
  public ObjectMapper objectMapper() {
    return objectMapper;
  }

  @Override
  public SearchEngineClient getSearchEngineClient() {
    return searchEngineClient;
  }

  @Override
  public BatchRequest createBatchRequest() {
    return new OpensearchBatchRequest(client, new OpensearchScriptBuilder());
  }

  @Override
  public ExporterEntityCacheProvider getExporterEntityCacheProvider() {
    return entityCacheLoader;
  }

  @Override
  public void close() throws IOException {
    if (ownsClient) {
      client._transport().close();
    }
  }

  record OpensearchExporterEntityCacheProvider(OpenSearchClient client)
      implements ExporterEntityCacheProvider {

    @Override
    public CacheLoader<String, CachedBatchOperationEntity> getBatchOperationCacheLoader(
        final String batchOperationReadIndices) {
      return new OpenSearchBatchOperationCacheLoader(client, batchOperationReadIndices);
    }

    @Override
    public CacheLoader<Long, CachedProcessEntity> getProcessCacheLoader(
        final String processIndexName,
        final ExtensionPropertyConfiguration extensionPropertiesConfiguration) {
      return new OpenSearchProcessCacheLoader(
          client, processIndexName, extensionPropertiesConfiguration);
    }

    @Override
    public CacheLoader<Long, CachedDecisionRequirementsEntity> getDecisionRequirementsCacheLoader(
        final String decisionRequirementsIndexName) {
      return new OpenSearchDecisionRequirementsCacheLoader(client, decisionRequirementsIndexName);
    }

    @Override
    public CacheLoader<String, CachedFormEntity> getFormCacheLoader(final String formIndexName) {
      return new OpenSearchFormCacheLoader(client, formIndexName);
    }
  }
}
