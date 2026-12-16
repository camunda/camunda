/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.query;

import static io.camunda.search.clients.query.SearchQueryBuilders.exists;
import static io.camunda.search.clients.query.SearchQueryBuilders.existsIfNegated;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.filter.Operation;
import java.util.List;
import org.junit.jupiter.api.Test;

class SearchQueryBuildersTest {

  private static final String FIELD = "someField";

  @Test
  void shouldRequireExistenceForNotEquals() {
    // given
    final List<Operation<Long>> operations = List.of(Operation.neq(37L));

    // when
    final var queries = existsIfNegated(FIELD, operations);

    // then
    assertThat(queries).containsExactly(exists(FIELD));
  }

  @Test
  void shouldRequireExistenceForNotIn() {
    // given
    final List<Operation<Long>> operations = List.of(Operation.notIn(37L, 38L));

    // when
    final var queries = existsIfNegated(FIELD, operations);

    // then
    assertThat(queries).containsExactly(exists(FIELD));
  }

  @Test
  void shouldAddExistenceOnlyOnceForSeveralNegations() {
    // given
    final List<Operation<Long>> operations =
        List.of(Operation.neq(37L), Operation.notIn(38L, 39L), Operation.neq(40L));

    // when
    final var queries = existsIfNegated(FIELD, operations);

    // then
    assertThat(queries).containsExactly(exists(FIELD));
  }

  @Test
  void shouldRequireExistenceWhenNegationIsCombinedWithPositiveOperations() {
    // given
    final List<Operation<Long>> operations = List.of(Operation.in(1L, 2L), Operation.neq(37L));

    // when
    final var queries = existsIfNegated(FIELD, operations);

    // then
    assertThat(queries).containsExactly(exists(FIELD));
  }

  @Test
  void shouldNotAddExistenceForPositiveOperations() {
    // given
    final List<Operation<Long>> operations =
        List.of(Operation.eq(37L), Operation.in(1L, 2L), Operation.gt(5L));

    // when
    final var queries = existsIfNegated(FIELD, operations);

    // then
    assertThat(queries).isEmpty();
  }

  @Test
  void shouldNotAddExistenceForExplicitNotExists() {
    // given an explicit request for documents without the field
    final List<Operation<Long>> operations = List.of(Operation.exists(false));

    // when
    final var queries = existsIfNegated(FIELD, operations);

    // then
    assertThat(queries).isEmpty();
  }

  @Test
  void shouldNotAddExistenceForEmptyOrMissingOperations() {
    // when / then
    assertThat(existsIfNegated(FIELD, List.of())).isEmpty();
    assertThat(existsIfNegated(FIELD, null)).isEmpty();
  }
}
