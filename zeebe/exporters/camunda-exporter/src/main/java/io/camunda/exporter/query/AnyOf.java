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
 * Represents a logical OR of multiple query expressions. This is used to construct queries that
 * match if any of the provided expressions are satisfied.
 */
@NullMarked
record AnyOf(List<QueryExpr> exprs) implements QueryExpr {

  AnyOf {
    if (exprs.isEmpty()) {
      throw new IllegalArgumentException("anyOf must have at least one expression");
    }
  }

  @Override
  public co.elastic.clients.elasticsearch._types.query_dsl.Query toElasticsearchQuery() {
    return co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.bool(
        b ->
            b.should(exprs.stream().map(QueryExpr::toElasticsearchQuery).toList())
                .minimumShouldMatch("1"));
  }

  @Override
  public org.opensearch.client.opensearch._types.query_dsl.Query toOpenSearchQuery() {
    return org.opensearch.client.opensearch._types.query_dsl.QueryBuilders.bool()
        .should(exprs.stream().map(QueryExpr::toOpenSearchQuery).toList())
        .minimumShouldMatch("1")
        .build()
        .toQuery();
  }
}
