/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.storageordinal;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import io.camunda.search.connect.es.ElasticsearchConnector;
import io.camunda.search.test.utils.SearchDBExtension;
import io.camunda.webapps.schema.entities.StorageOrdinalEntity;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@DisabledIfSystemProperty(
    named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
    matches = "^(?=\\s*\\S).*$",
    disabledReason = "Excluding from AWS OS IT CI")
final class ElasticsearchStorageOrdinalRepositoryIT extends StorageOrdinalRepositoryIT {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(ElasticsearchStorageOrdinalRepositoryIT.class);

  private final ElasticsearchAsyncClient client;

  ElasticsearchStorageOrdinalRepositoryIT() {
    super("http://" + searchDB.esUrl(), true);
    client = new ElasticsearchConnector(config.getConnect()).createAsyncClient();
  }

  @Override
  protected StorageOrdinalRepository createRepository(final String indexName) {
    return new ElasticsearchStorageOrdinalRepository(indexName, client, Runnable::run, LOGGER);
  }

  @Override
  protected void index(final StorageOrdinalEntity entity) {
    client
        .index(
            b ->
                b.index(storageOrdinalIndex.getFullQualifiedName())
                    .id(entity.getId())
                    .document(entity))
        .join();
  }
}
