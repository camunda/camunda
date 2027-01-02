/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.query;

import java.util.List;
import org.jspecify.annotations.NullMarked;

/**
 * Represents a logical AND of multiple query expressions. This is used to construct queries that
 * match if all of the provided expressions are satisfied.
 */
@NullMarked
record AllOf(List<QueryExpr> exprs) implements QueryExpr {

  AllOf {
    if (exprs.isEmpty()) {
      throw new IllegalArgumentException("allOf must have at least one expression");
    }
  }

  @Override
  public co.elastic.clients.elasticsearch._types.query_dsl.Query toElasticsearchQuery() {
    return co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.bool(
        b -> b.filter(exprs.stream().map(QueryExpr::toElasticsearchQuery).toList()));
  }

  @Override
  public org.opensearch.client.opensearch._types.query_dsl.Query toOpenSearchQuery() {
    return org.opensearch.client.opensearch._types.query_dsl.QueryBuilders.bool()
        .filter(exprs.stream().map(QueryExpr::toOpenSearchQuery).toList())
        .build()
        .toQuery();
  }
}
