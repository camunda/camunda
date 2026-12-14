/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import java.io.IOException;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Deletes indices and data streams by exact name. Both deletes are idempotent: a name that is
 * already gone counts as deleted, so a call may go through the {@link Retrier}. Each delete first
 * passes the {@link Fence}, so a pod that lost the token deletes nothing.
 */
@NullMarked
public final class IndexDeleter {

  private static final Logger LOG = LoggerFactory.getLogger(IndexDeleter.class);

  private final ElasticsearchClient client;
  private final Retrier retrier;
  private final Fence fence;

  public IndexDeleter(final ElasticsearchClient client, final Retrier retrier, final Fence fence) {
    this.client = client;
    this.retrier = retrier;
    this.fence = fence;
  }

  public void deleteIndex(final String name) throws IOException {
    retrier.call(
        "delete " + name,
        () -> {
          fence.check();
          return client.indices().delete(d -> d.index(name).ignoreUnavailable(true));
        });
    LOG.info("deleted index {}", name);
  }

  public void deleteDataStream(final String name) throws IOException {
    retrier.call(
        "delete the data stream " + name,
        () -> {
          fence.check();
          try {
            return client.indices().deleteDataStream(d -> d.name(name)).acknowledged();
          } catch (final ElasticsearchException e) {
            if (e.status() == 404) {
              return true;
            }
            throw e;
          }
        });
    LOG.info("deleted data stream {}", name);
  }
}
