/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import java.io.IOException;

/** A {@link Fence} for tests that run a migrate step against a real Elasticsearch. */
public final class TestFences {

  private TestFences() {}

  /** A fence of a new pod that has acquired the state document for the job. */
  public static Fence acquired(final ElasticsearchClient client, final String job)
      throws IOException {
    final var store = new StateStore(client, new Retrier());
    store.acquire(job);
    return new Fence(store, job);
  }
}
