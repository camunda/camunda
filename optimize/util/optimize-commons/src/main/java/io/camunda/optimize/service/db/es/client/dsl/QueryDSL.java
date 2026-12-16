/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.client.dsl;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TermQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.TermsQuery;
import java.util.Arrays;
import java.util.Collection;

/**
 * Short forms for the Elasticsearch queries that would otherwise nest lambdas, named as in the
 * OpenSearch {@code QueryDSL} so a query reads the same on both databases.
 */
public interface QueryDSL {

  static Query and(final Query... queries) {
    return BoolQuery.of(q -> q.must(Arrays.asList(queries)))._toQuery();
  }

  static Query term(final String field, final String value) {
    return TermQuery.of(q -> q.field(field).value(value))._toQuery();
  }

  static Query stringTerms(final String field, final Collection<String> values) {
    return TermsQuery.of(
            q -> q.field(field).terms(t -> t.value(values.stream().map(FieldValue::of).toList())))
        ._toQuery();
  }
}
