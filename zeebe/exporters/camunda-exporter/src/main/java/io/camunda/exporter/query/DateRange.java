/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.query;

import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.opensearch.client.json.JsonData;

@NullMarked
record DateRange(
    String field,
    @Nullable String gte,
    @Nullable String gt,
    @Nullable String lte,
    @Nullable String lt)
    implements RangeBuilder<String>, QueryExpr {

  static RangeBuilder<String> builder(final String field) {
    return new DateRange(field, null, null, null, null);
  }

  @Override
  public RangeBuilder<String> gte(final String value) {
    return new DateRange(field, value, gt, lte, lt);
  }

  @Override
  public RangeBuilder<String> gt(final String value) {
    return new DateRange(field, gte, value, lte, lt);
  }

  @Override
  public RangeBuilder<String> lte(final String value) {
    return new DateRange(field, gte, gt, value, lt);
  }

  @Override
  public RangeBuilder<String> lt(final String value) {
    return new DateRange(field, gte, gt, lte, value);
  }

  @Override
  public QueryExpr build() {
    if (gte == null && gt == null && lte == null && lt == null) {
      throw new IllegalArgumentException(
          "dateRange must have at least one of gte, gt, lte, or lt set");
    }
    return this;
  }

  @Override
  public co.elastic.clients.elasticsearch._types.query_dsl.Query toElasticsearchQuery() {
    return co.elastic.clients.elasticsearch._types.query_dsl.QueryBuilders.range(
        r -> r.date(d -> d.field(field).gte(gte).gt(gt).lte(lte).lt(lt)));
  }

  @Override
  public org.opensearch.client.opensearch._types.query_dsl.Query toOpenSearchQuery() {
    return org.opensearch.client.opensearch._types.query_dsl.QueryBuilders.range()
        .field(field)
        .gte(toJsonData(gte))
        .gt(toJsonData(gt))
        .lte(toJsonData(lte))
        .lt(toJsonData(lt))
        .build()
        .toQuery();
  }

  private @Nullable JsonData toJsonData(final @Nullable String value) {
    return value == null ? null : JsonData.of(value);
  }
}
