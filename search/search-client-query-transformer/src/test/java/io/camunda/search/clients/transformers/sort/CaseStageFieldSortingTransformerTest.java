/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.sort;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.search.clients.transformers.ServiceTransformers;
import io.camunda.search.query.SearchQueryBuilders;
import io.camunda.search.sort.CaseStageSort;
import io.camunda.search.sort.SortOrder;
import io.camunda.webapps.schema.descriptors.IndexDescriptors;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import org.junit.jupiter.api.Test;

class CaseStageFieldSortingTransformerTest extends AbstractSortTransformerTest {

  @Test
  void shouldSortByTheElementId() {
    // given
    final var request =
        SearchQueryBuilders.caseStageSearchQuery(q -> q.sort(s -> s.elementId().desc()));

    // when
    final var sort = transformRequest(request);

    // then
    assertThat(sort.getFirst().field().field()).isEqualTo(CaseTemplate.ELEMENT_ID);
    assertThat(sort.getFirst().field().order()).isEqualTo(SortOrder.DESC);
  }

  @Test
  void shouldSortByTheElementIdAscendingWhenNoSortIsGiven() {
    // given
    final var request = SearchQueryBuilders.caseStageSearchQuery(q -> q);

    // when
    final var sort = transformRequest(request);

    // then the stages of a case come in a deterministic order
    assertThat(sort).hasSize(1);
    assertThat(sort.getFirst().field().field()).isEqualTo(CaseTemplate.ELEMENT_ID);
    assertThat(sort.getFirst().field().order()).isEqualTo(SortOrder.ASC);
  }

  @Test
  void shouldRejectAnUnknownSortField() {
    // given
    final var transformer =
        ServiceTransformers.newInstance(new IndexDescriptors("", true))
            .getFieldSortingTransformer(CaseStageSort.class);

    // when / then
    assertThatThrownBy(() -> transformer.apply("unknownField"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unknownField");
  }
}
