/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.storageordinal;

import io.camunda.search.connect.os.OpensearchConnector;
import io.camunda.webapps.schema.entities.StorageOrdinalEntity;
import java.io.IOException;
import java.io.UncheckedIOException;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class OpenSearchStorageOrdinalRepositoryIT extends StorageOrdinalRepositoryIT {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(OpenSearchStorageOrdinalRepositoryIT.class);

  private final OpenSearchAsyncClient client;

  OpenSearchStorageOrdinalRepositoryIT() {
    super(searchDB.osUrl(), false);
    client = new OpensearchConnector(config.getConnect()).createAsyncClient();
  }

  @Override
  protected StorageOrdinalRepository createRepository(final String indexName) {
    return new OpenSearchStorageOrdinalRepository(indexName, client, Runnable::run, LOGGER);
  }

  @Override
  protected void index(final StorageOrdinalEntity entity) {
    try {
      client
          .index(
              b ->
                  b.index(storageOrdinalIndex.getFullQualifiedName())
                      .id(entity.getId())
                      .document(entity))
          .join();
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
