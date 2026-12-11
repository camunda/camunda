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
import org.jspecify.annotations.Nullable;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.opensearch._types.OpenSearchException;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.httpclient5.ResponseException;

/**
 * Checks a transport with new credentials against Elasticsearch or OpenSearch, either by reading a
 * tenant's schema version, or by only asking whether the service accepts them.
 */
@NullMarked
final class SearchConnectionCheck {

  /** The id of the document that holds the schema version in the metadata index. */
  private static final String SCHEMA_VERSION = "schema-version";

  private final @Nullable String metadataIndex;
  private final boolean healthCheckEnabled;

  private SearchConnectionCheck(
      final @Nullable String metadataIndex, final boolean healthCheckEnabled) {
    this.metadataIndex = metadataIndex;
    this.healthCheckEnabled = healthCheckEnabled;
  }

  /**
   * Reads the cluster health (unless the tenant turned the health check off) and the tenant's
   * schema version, which needs the credentials to be accepted and to have read access to the
   * tenant's indices.
   */
  static SearchConnectionCheck readingSchemaVersion(
      final boolean elasticsearch, final String indexPrefix, final boolean healthCheckEnabled) {
    return new SearchConnectionCheck(
        new MetadataIndex(indexPrefix, elasticsearch).getFullQualifiedName(), healthCheckEnabled);
  }

  /**
   * Asks the service for its version, which only needs the credentials to be accepted: a user that
   * may not read it is still let in.
   */
  static SearchConnectionCheck authenticating() {
    return new SearchConnectionCheck(null, false);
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
      if (metadataIndex == null && statusIn(e).orElse(0) == 403) {
        return;
      }
      throw classify(e);
    }
  }

  private void check(final ElasticsearchTransport transport) throws IOException {
    final var client = new ElasticsearchClient(transport);
    final var index = metadataIndex;
    if (index == null) {
      client.info();
      return;
    }
    if (healthCheckEnabled) {
      client.cluster().health();
    }
    try {
      client.get(request -> request.index(index).id(SCHEMA_VERSION), Object.class);
    } catch (final ElasticsearchException e) {
      if (e.status() != 404) {
        throw e;
      }
    }
  }

  private void check(final OpenSearchTransport transport) throws IOException {
    final var client = new OpenSearchClient(transport);
    final var index = metadataIndex;
    if (index == null) {
      client.info();
      return;
    }
    if (healthCheckEnabled) {
      client.cluster().health();
    }
    try {
      client.get(request -> request.index(index).id(SCHEMA_VERSION), Object.class);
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
    final var status = statusIn(failure);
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
    if (failure instanceof IOException) {
      return ClientCheckException.unreachable("The search engine couldn't be reached", failure);
    }
    return failure;
  }

  /** The HTTP status of the first response among the failure and its causes. */
  private static OptionalInt statusIn(final Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      final var status = status(cause);
      if (status.isPresent()) {
        return status;
      }
    }
    return OptionalInt.empty();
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
