/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.es.client.dsl;

import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.and;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.stringTerms;
import static io.camunda.optimize.service.db.es.client.dsl.QueryDSL.term;
import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import java.util.List;
import org.junit.jupiter.api.Test;

class QueryDSLTest {

  @Test
  void shouldMatchOneValueOfAField() {
    assertThat(json(term("memberType", "USER")))
        .isEqualTo("{\"term\":{\"memberType\":{\"value\":\"USER\"}}}");
  }

  @Test
  void shouldMatchAnyOfSeveralValuesOfAField() {
    assertThat(json(stringTerms("memberId", List.of("a", "b"))))
        .isEqualTo("{\"terms\":{\"memberId\":[\"a\",\"b\"]}}");
  }

  @Test
  void shouldRequireEveryQuery() {
    assertThat(json(and(term("memberType", "USER"), stringTerms("memberId", List.of("a")))))
        .isEqualTo(
            "{\"bool\":{\"must\":[{\"term\":{\"memberType\":{\"value\":\"USER\"}}},"
                + "{\"terms\":{\"memberId\":[\"a\"]}}]}}");
  }

  private static String json(final Query query) {
    return JsonpUtils.toJsonString(query, new JacksonJsonpMapper());
  }
}
