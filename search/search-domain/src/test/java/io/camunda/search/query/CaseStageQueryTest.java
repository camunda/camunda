/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.query;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.filter.Operation;
import io.camunda.search.sort.SortOption.FieldSorting;
import io.camunda.search.sort.SortOrder;
import org.junit.jupiter.api.Test;

class CaseStageQueryTest {

  @Test
  void shouldDefaultToEmptyFilterAndSort() {
    // when
    final var query = SearchQueryBuilders.caseStageSearchQuery().build();

    // then
    assertThat(query.filter().caseKeyOperations()).isNotNull().isEmpty();
    assertThat(query.sort().getFieldSortings()).isNotNull().isEmpty();
  }

  @Test
  void shouldAccumulateCaseKeyOperations() {
    // when
    final var query =
        SearchQueryBuilders.caseStageSearchQuery(q -> q.filter(f -> f.caseKeys(1L).caseKeys(2L)));

    // then
    assertThat(query.filter().caseKeyOperations())
        .containsExactly(Operation.eq(1L), Operation.eq(2L));
  }

  @Test
  void shouldSortByTheElementId() {
    // when
    final var query =
        SearchQueryBuilders.caseStageSearchQuery(q -> q.sort(s -> s.elementId().desc()));

    // then
    assertThat(query.sort().getFieldSortings())
        .containsExactly(new FieldSorting("elementId", SortOrder.DESC));
  }
}
