/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.query;

/**
 * Interface for query expressions that can be converted to Elasticsearch and OpenSearch queries.
 */
public interface QueryExpr {

  static QueryExpr exists(final String field) {
    return new Exists(field);
  }

  static QueryExpr term(final String field, final String term) {
    return new Term(field, Value.of(term));
  }

  static QueryExpr term(final String field, final long term) {
    return new Term(field, Value.of(term));
  }

  co.elastic.clients.elasticsearch._types.query_dsl.Query toElasticsearchQuery();

  org.opensearch.client.opensearch._types.query_dsl.Query toOpenSearchQuery();
}
