/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.sort;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.query.SearchQueryBuilders;
import io.camunda.search.sort.SortOrder;
import org.junit.jupiter.api.Test;

class WaitStateSortTest extends AbstractSortTransformerTest {

  @Test
  void shouldSortByStartDateWithMissingDatesLast() {
    // given
    final var request =
        SearchQueryBuilders.elementInstanceWaitStateSearchQuery(
            q -> q.sort(s -> s.startDate().asc()));

    // when
    final var sort = transformRequest(request);

    // then
    assertThat(sort).extracting(s -> s.field().field()).containsExactly("startDate", "id");
    assertThat(sort.getFirst().field().order()).isEqualTo(SortOrder.ASC);
    assertThat(sort.getFirst().field().missing()).isEqualTo("_last");
  }
}
