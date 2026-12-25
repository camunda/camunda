/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.filter;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CaseFilterTest {

  @Test
  void shouldDropStageFiltersWithoutOperations() {
    // given
    final var filter =
        FilterBuilders.caseFilter(
            f ->
                f.stages(s -> s)
                    .stages(s -> s.elementIds("review"))
                    .stages(s -> s.states("ACTIVE")));

    // when
    final var stageFilters = filter.nonEmptyStageFilters();

    // then
    assertThat(stageFilters).hasSize(2);
    assertThat(stageFilters).noneMatch(CaseStageFilter::isEmpty);
  }

  @Test
  void shouldHaveNoStageFiltersWhenAllAreEmpty() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.stages(s -> s));

    // when / then
    assertThat(filter.nonEmptyStageFilters()).isEmpty();
  }
}
