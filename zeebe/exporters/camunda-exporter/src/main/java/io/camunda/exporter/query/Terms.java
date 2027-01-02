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

@NullMarked
record Terms(String field, List<? extends Value<?>> terms) implements QueryExpr {

  Terms {
    if (terms.isEmpty()) {
      throw new IllegalArgumentException("terms must have at least one term");
    }
  }

  @Override
  public co.elastic.clients.elasticsearch._types.query_dsl.Query toElasticsearchQuery() {
    return co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.terms(
        b ->
            b.field(field)
                .terms(
                    t -> t.value(terms.stream().map(Value::toElasticsearchFieldValue).toList())));
  }

  @Override
  public org.opensearch.client.opensearch._types.query_dsl.Query toOpenSearchQuery() {
    return org.opensearch.client.opensearch._types.query_dsl.QueryBuilders.terms()
        .field(field)
        .terms(t -> t.value(terms.stream().map(Value::toOpenSearchFieldValue).toList()))
        .build()
        .toQuery();
  }
}
