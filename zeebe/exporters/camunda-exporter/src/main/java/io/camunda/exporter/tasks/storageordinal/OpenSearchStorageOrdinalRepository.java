/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.storageordinal;

import io.camunda.exporter.tasks.util.OpensearchRepository;
import io.camunda.webapps.schema.descriptors.index.StorageOrdinalIndex;
import io.camunda.webapps.schema.entities.StorageOrdinalEntity;
import io.camunda.webapps.schema.entities.StorageOrdinalState;
import io.camunda.zeebe.exporter.api.ExporterException;
import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import javax.annotation.WillCloseWhenClosed;
import org.opensearch.client.opensearch.OpenSearchAsyncClient;
import org.opensearch.client.opensearch.core.MgetResponse;
import org.opensearch.client.opensearch.core.get.GetResult;
import org.opensearch.client.opensearch.core.mget.MultiGetResponseItem;
import org.slf4j.Logger;

public class OpenSearchStorageOrdinalRepository extends OpensearchRepository
    implements StorageOrdinalRepository {

  private final String indexName;

  public OpenSearchStorageOrdinalRepository(
      final String indexName,
      @WillCloseWhenClosed final OpenSearchAsyncClient client,
      final Executor executor,
      final Logger logger) {
    super(client, executor, logger);
    this.indexName = indexName;
  }

  @Override
  public CompletionStage<Map<Integer, StorageOrdinalState>> getStates(
      final Collection<Integer> storageOrdinals) {
    if (storageOrdinals.isEmpty()) {
      // a multi-get without ids is rejected by OpenSearch
      return CompletableFuture.completedFuture(Map.of());
    }

    final var ids = storageOrdinals.stream().distinct().map(String::valueOf).toList();
    try {
      return client
          .mget(
              r -> r.index(indexName).ids(ids).sourceIncludes(List.of(StorageOrdinalIndex.STATE)),
              StorageOrdinalEntity.class)
          .thenApplyAsync(this::toStates, executor);
    } catch (final IOException e) {
      return CompletableFuture.failedFuture(
          new ExporterException(
              String.format("Failed to look up storage ordinals %s in index [%s]", ids, indexName),
              e));
    }
  }

  private Map<Integer, StorageOrdinalState> toStates(
      final MgetResponse<StorageOrdinalEntity> response) {
    final Map<Integer, StorageOrdinalState> states = new HashMap<>();
    for (final MultiGetResponseItem<StorageOrdinalEntity> item : response.docs()) {
      if (item.isFailure()) {
        final var failure = item.failure();
        throw new ExporterException(
            String.format(
                "Failed to look up storage ordinal [%s] in index [%s]: %s",
                failure.id(), indexName, failure.error().reason()));
      }

      final GetResult<StorageOrdinalEntity> result = item.result();
      if (result.found() && result.source() != null) {
        states.put(Integer.valueOf(result.id()), result.source().getState());
      }
    }
    return states;
  }
}
