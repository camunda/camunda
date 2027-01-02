/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.query;

import org.jspecify.annotations.NullMarked;

@NullMarked
record Exists(String field) implements QueryExpr {

  @Override
  public co.elastic.clients.elasticsearch._types.query_dsl.Query toElasticsearchQuery() {
    return co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.exists(
        e -> e.field(field));
  }

  @Override
  public org.opensearch.client.opensearch._types.query_dsl.Query toOpenSearchQuery() {
    return org.opensearch.client.opensearch._types.query_dsl.QueryBuilders.exists()
        .field(field)
        .build()
        .toQuery();
  }
}
