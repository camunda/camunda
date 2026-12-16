/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.archiver;

import static io.camunda.exporter.utils.QueryJsonUtils.toNormalisedJson;
import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ArchiverQueriesTest {
  private static final String EXPECTED_STANDALONE_DECISION_INSTANCES_QUERY =
      """
      {
        "bool" : {
          "filter" : [ {
            "range" : {
              "evaluationDate" : {
                "lte" : "now-1h"
              }
            }
          }, {
            "term" : {
              "partitionId" : {
                "value" : 2
              }
            }
          }, {
            "term" : {
              "processInstanceKey" : {
                "value" : -1
              }
            }
          } ]
        }
      }""";

  @Test
  void shouldBuildStandaloneDecisionInstancesQueryForElasticsearch() {
    // given
    final var expr = ArchiverQueries.standaloneDecisionInstances("now-1h", 2);

    // when
    final var query = expr.toElasticsearchQuery();

    // then
    final var json = toNormalisedJson(query);
    assertThat(json).isEqualTo(EXPECTED_STANDALONE_DECISION_INSTANCES_QUERY);
  }

  @Test
  void shouldBuildStandaloneDecisionInstancesQueryForOpenSearch() {
    // given
    final var expr = ArchiverQueries.standaloneDecisionInstances("now-1h", 2);

    // when
    final var query = expr.toOpenSearchQuery();

    // then
    final var json = toNormalisedJson(query);
    assertThat(json).isEqualTo(EXPECTED_STANDALONE_DECISION_INSTANCES_QUERY);
  }
}
