/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.deletion;

import co.elastic.clients.elasticsearch.ElasticsearchAsyncClient;
import io.camunda.search.connect.es.ElasticsearchConnector;
import io.camunda.search.test.utils.SearchDBExtension;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@DisabledIfSystemProperty(
    named = SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL,
    matches = "^(?=\\s*\\S).*$",
    disabledReason = "Excluding from AWS OS IT CI")
final class ElasticsearchDeletionRepositoryIT extends DeletionRepositoryIT {
  private static final Logger LOGGER =
      LoggerFactory.getLogger(ElasticsearchDeletionRepositoryIT.class);

  @AutoClose private final ElasticsearchAsyncClient client;

  ElasticsearchDeletionRepositoryIT() {
    super("http://" + searchDB.esUrl(), true);
    client = new ElasticsearchConnector(config.getConnect()).createAsyncClient();
  }

  @Override
  protected DeletionRepository createRepository() {
    return new ElasticsearchDeletionRepository(
        deleterConfig,
        retentionConfig,
        retentionMode,
        PARTITION_ID,
        listViewTemplate,
        client,
        Runnable::run,
        metrics,
        LOGGER);
  }
}
