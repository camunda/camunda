/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.TransportException;
import io.camunda.secretstore.refresh.ClientCheckException;
import io.camunda.webapps.schema.descriptors.index.MetadataIndex;
import java.io.IOException;
import java.util.OptionalInt;
import org.jspecify.annotations.NullMarked;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.OpenSearchException;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ResponseException;

/**
 * Checks a transport with new credentials against the tenant's Elasticsearch or OpenSearch: it
 * reads the cluster health (unless the tenant turned the health check off) and the tenant's schema
 * version, which needs the credentials to be accepted and to have read access to the tenant's
 * indices.
 */
@NullMarked
final class SearchConnectionCheck {

  /** The id of the document that holds the schema version in the metadata index. */
  private static final String SCHEMA_VERSION = "schema-version";

  private final String metadataIndex;
  private final boolean healthCheckEnabled;

  SearchConnectionCheck(
      final boolean elasticsearch, final String indexPrefix, final boolean healthCheckEnabled) {
    metadataIndex = new MetadataIndex(indexPrefix, elasticsearch).getFullQualifiedName();
    this.healthCheckEnabled = healthCheckEnabled;
  }

  void check(final Object transport) throws Exception {
    try {
      switch (transport) {
        case final ElasticsearchTransport elasticsearch -> check(elasticsearch);
        case final OpenSearchTransport opensearch -> check(opensearch);
        default ->
            throw new IllegalArgumentException(
                "Expected an Elasticsearch or OpenSearch transport, but got " + transport);
      }
    } catch (final IOException | RuntimeException e) {
      throw classify(e);
    }
  }

  private void check(final ElasticsearchTransport transport) throws IOException {
    final var client = new ElasticsearchClient(transport);
    if (healthCheckEnabled) {
      client.cluster().health();
    }
    try {
      client.get(request -> request.index(metadataIndex).id(SCHEMA_VERSION), Object.class);
    } catch (final ElasticsearchException e) {
      if (e.status() != 404) {
        throw e;
      }
    }
  }

  private void check(final OpenSearchTransport transport) throws IOException {
    final var client = new OpenSearchClient(transport);
    if (healthCheckEnabled) {
      client.cluster().health();
    }
    try {
      client.get(request -> request.index(metadataIndex).id(SCHEMA_VERSION), Object.class);
    } catch (final OpenSearchException e) {
      if (e.status() != 404) {
        throw e;
      }
    }
  }

  /**
   * Tells credentials that were rejected (HTTP 401) or denied access (HTTP 403) from a service that
   * couldn't be reached (a request that failed without a response).
   */
  private static Exception classify(final Exception failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      final var status = status(cause);
      if (status.isPresent()) {
        if (status.getAsInt() == 401) {
          return ClientCheckException.authenticationFailed(
              "The search engine rejected the credentials", failure);
        }
        if (status.getAsInt() == 403) {
          return ClientCheckException.authenticationFailed(
              "The search engine accepted the credentials, but denied them access", failure);
        }
        return failure;
      }
    }
    if (failure instanceof IOException) {
      return ClientCheckException.unreachable("The search engine couldn't be reached", failure);
    }
    return failure;
  }

  private static OptionalInt status(final Throwable failure) {
    return switch (failure) {
      case final ElasticsearchException e -> OptionalInt.of(e.status());
      case final TransportException e -> OptionalInt.of(e.statusCode());
      case final OpenSearchException e -> OptionalInt.of(e.status());
      case final ResponseException e -> OptionalInt.of(e.status());
      default -> OptionalInt.empty();
    };
  }
}
