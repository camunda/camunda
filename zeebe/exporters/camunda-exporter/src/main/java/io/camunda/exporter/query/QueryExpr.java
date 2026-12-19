/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.query;

import java.util.Arrays;
import java.util.List;
import org.jspecify.annotations.NullMarked;

/**
 * Interface for query expressions that can be converted to Elasticsearch and OpenSearch queries.
 */
@NullMarked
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

  static QueryExpr terms(final String field, final String... terms) {
    return termsString(field, List.of(terms));
  }

  static QueryExpr terms(final String field, final long... terms) {
    return termsLong(field, Arrays.stream(terms).boxed().toList());
  }

  static QueryExpr terms(final String field, final List<? extends Value<?>> terms) {
    return new Terms(field, List.copyOf(terms));
  }

  static QueryExpr termsString(final String field, final List<String> terms) {
    return terms(field, terms.stream().map(Value::of).toList());
  }

  static QueryExpr termsLong(final String field, final List<Long> terms) {
    return terms(field, terms.stream().map(Value::of).toList());
  }

  static RangeBuilder<Long> longRange(final String field) {
    return LongRange.builder(field);
  }

  static RangeBuilder<String> dateRange(final String field) {
    return DateRange.builder(field);
  }

  static QueryExpr not(final QueryExpr expr) {
    return new Not(expr);
  }

  static QueryExpr allOf(final QueryExpr... exprs) {
    return allOf(List.of(exprs));
  }

  static QueryExpr allOf(final List<QueryExpr> exprs) {
    return new AllOf(List.copyOf(exprs));
  }

  static QueryExpr anyOf(final QueryExpr... exprs) {
    return anyOf(List.of(exprs));
  }

  static QueryExpr anyOf(final List<QueryExpr> exprs) {
    return new AnyOf(List.copyOf(exprs));
  }

  co.elastic.clients.elasticsearch._types.query_dsl.Query toElasticsearchQuery();

  org.opensearch.client.opensearch._types.query_dsl.Query toOpenSearchQuery();
}
