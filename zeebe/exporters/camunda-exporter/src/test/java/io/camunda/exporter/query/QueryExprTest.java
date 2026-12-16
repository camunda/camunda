/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.query;

import static io.camunda.exporter.query.QueryExpr.allOf;
import static io.camunda.exporter.query.QueryExpr.anyOf;
import static io.camunda.exporter.query.QueryExpr.dateRange;
import static io.camunda.exporter.query.QueryExpr.exists;
import static io.camunda.exporter.query.QueryExpr.longRange;
import static io.camunda.exporter.query.QueryExpr.not;
import static io.camunda.exporter.query.QueryExpr.term;
import static io.camunda.exporter.query.QueryExpr.terms;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class QueryExprTest {
  private final ObjectMapper objectMapper =
      new ObjectMapper()
          .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
          .enable(SerializationFeature.INDENT_OUTPUT);
  private final JacksonJsonpMapper jacksonJsonpMapper = new JacksonJsonpMapper();

  @ParameterizedTest
  @MethodSource("exprProvider")
  void shouldConvertQueryExprToElasticsearchQuery(final QueryExpr expr, final String expected)
      throws JsonProcessingException {
    // given/when
    final var query = expr.toElasticsearchQuery();

    // then
    final String json = toNormalisedJson(JsonpUtils.toJsonString(query, jacksonJsonpMapper));

    assertThat(json).isEqualTo(expected);
  }

  @ParameterizedTest
  @MethodSource("exprProvider")
  void shouldConvertQueryExprToOpenSearchQuery(final QueryExpr expr, final String expected)
      throws JsonProcessingException {
    // given/when
    final var query = expr.toOpenSearchQuery();

    // then
    final String json = toNormalisedJson(query.toJsonString());

    assertThat(json).isEqualTo(expected);
  }

  @Test
  void shouldThrowExceptionIfEmptyListPassedToAnyOf() {
    // given
    final var exprs = List.<QueryExpr>of();

    // when/then
    assertThatThrownBy(() -> anyOf(exprs))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("anyOf must have at least one expression");
  }

  @Test
  void shouldThrowExceptionIfEmptyListPassedToAllOf() {
    // given
    final var exprs = List.<QueryExpr>of();

    // when/then
    assertThatThrownBy(() -> allOf(exprs))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("allOf must have at least one expression");
  }

  @Test
  void shouldThrowExceptionIfEmptyListPassedToTerms() {
    // given
    final var exprs = List.<Value<String>>of();

    // when/then
    assertThatThrownBy(() -> terms("field", exprs))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("terms must have at least one term");
  }

  @Test
  void shouldThrowExceptionIfNoBoundsSetWhenBuildingDateRange() {
    // given
    final var range = dateRange("field");

    // when/then
    assertThatThrownBy(range::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("dateRange must have at least one of gte, gt, lte, or lt set");
  }

  @Test
  void shouldThrowExceptionIfNoBoundsSetWhenBuildingLongRange() {
    // given
    final var range = longRange("field");

    // when/then
    assertThatThrownBy(range::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("longRange must have at least one of gte, gt, lte, or lt set");
  }

  static Stream<Arguments> exprProvider() {
    return Stream.of(
        Arguments.of(
            term("stringField", "value"),
            """
            {
              "term" : {
                "stringField" : {
                  "value" : "value"
                }
              }
            }"""),
        Arguments.of(
            term("longField", 1234L),
            """
            {
              "term" : {
                "longField" : {
                  "value" : 1234
                }
              }
            }"""),
        Arguments.of(
            exists("myField"),
            """
            {
              "exists" : {
                "field" : "myField"
              }
            }"""),
        Arguments.of(
            terms("stringField", "value1", "value2"),
            """
            {
              "terms" : {
                "stringField" : [ "value1", "value2" ]
              }
            }"""),
        Arguments.of(
            terms("longField", 1234L, 45678L),
            """
            {
              "terms" : {
                "longField" : [ 1234, 45678 ]
              }
            }"""),
        Arguments.of(
            longRange("longField").gte(1234L).build(),
            """
            {
              "range" : {
                "longField" : {
                  "gte" : 1234
                }
              }
            }"""),
        Arguments.of(
            longRange("longField").gt(1234L).build(),
            """
            {
              "range" : {
                "longField" : {
                  "gt" : 1234
                }
              }
            }"""),
        Arguments.of(
            longRange("longField").lt(456L).build(),
            """
            {
              "range" : {
                "longField" : {
                  "lt" : 456
                }
              }
            }"""),
        Arguments.of(
            longRange("longField").lte(456L).build(),
            """
            {
              "range" : {
                "longField" : {
                  "lte" : 456
                }
              }
            }"""),
        Arguments.of(
            longRange("longField").gt(123L).lte(456L).build(),
            """
            {
              "range" : {
                "longField" : {
                  "gt" : 123,
                  "lte" : 456
                }
              }
            }"""),
        Arguments.of(
            dateRange("dateField").gte("2026-12-16T14:25:00Z").build(),
            """
            {
              "range" : {
                "dateField" : {
                  "gte" : "2026-12-16T14:25:00Z"
                }
              }
            }"""),
        Arguments.of(
            dateRange("dateField").gt("2026-12-16T14:25:00Z").build(),
            """
            {
              "range" : {
                "dateField" : {
                  "gt" : "2026-12-16T14:25:00Z"
                }
              }
            }"""),
        Arguments.of(
            dateRange("dateField").lt("2026-12-17T10:00:00Z").build(),
            """
            {
              "range" : {
                "dateField" : {
                  "lt" : "2026-12-17T10:00:00Z"
                }
              }
            }"""),
        Arguments.of(
            dateRange("dateField").lte("2026-12-17T10:00:00Z").build(),
            """
            {
              "range" : {
                "dateField" : {
                  "lte" : "2026-12-17T10:00:00Z"
                }
              }
            }"""),
        Arguments.of(
            dateRange("dateField").gt("2026-12-16T14:25:00Z").lte("2026-12-17T10:00:00Z").build(),
            """
            {
              "range" : {
                "dateField" : {
                  "gt" : "2026-12-16T14:25:00Z",
                  "lte" : "2026-12-17T10:00:00Z"
                }
              }
            }"""),
        Arguments.of(
            not(exists("someField")),
            """
            {
              "bool" : {
                "must_not" : [ {
                  "exists" : {
                    "field" : "someField"
                  }
                } ]
              }
            }"""),
        Arguments.of(
            allOf(exists("someField"), longRange("longField").gte(123L).build()),
            """
            {
              "bool" : {
                "filter" : [ {
                  "exists" : {
                    "field" : "someField"
                  }
                }, {
                  "range" : {
                    "longField" : {
                      "gte" : 123
                    }
                  }
                } ]
              }
            }"""),
        Arguments.of(
            anyOf(not(exists("someField")), term("someField", 0)),
            """
            {
              "bool" : {
                "minimum_should_match" : "1",
                "should" : [ {
                  "bool" : {
                    "must_not" : [ {
                      "exists" : {
                        "field" : "someField"
                      }
                    } ]
                  }
                }, {
                  "term" : {
                    "someField" : {
                      "value" : 0
                    }
                  }
                } ]
              }
            }"""));
  }

  private String toNormalisedJson(final String json) throws JsonProcessingException {
    return objectMapper.writeValueAsString(objectMapper.readValue(json, Map.class));
  }
}
