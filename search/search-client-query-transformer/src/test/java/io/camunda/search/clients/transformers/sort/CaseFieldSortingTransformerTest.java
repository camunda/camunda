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
import io.camunda.search.sort.CaseSort;
import io.camunda.search.sort.SortOrder;
import io.camunda.webapps.schema.descriptors.IndexDescriptors;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class CaseFieldSortingTransformerTest extends AbstractSortTransformerTest {

  private static Stream<Arguments> sortFields() {
    return Stream.of(
        sortField("caseKey", CaseSort.Builder::caseKey, "caseKey"),
        sortField("processInstanceKey", CaseSort.Builder::processInstanceKey, "processInstanceKey"),
        sortField(
            "processDefinitionId", CaseSort.Builder::processDefinitionId, "processDefinitionId"),
        sortField("businessId", CaseSort.Builder::businessId, "businessId"),
        sortField("title", CaseSort.Builder::title, "title"),
        sortField("state", CaseSort.Builder::state, "state"),
        sortField("tenantId", CaseSort.Builder::tenantId, "tenantId"));
  }

  private static Arguments sortField(
      final String name,
      final Function<CaseSort.Builder, CaseSort.Builder> field,
      final String documentField) {
    return Arguments.of(name, field, documentField);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("sortFields")
  void shouldSortByEveryField(
      final String name,
      final Function<CaseSort.Builder, CaseSort.Builder> field,
      final String documentField) {
    // given
    final var request =
        SearchQueryBuilders.caseSearchQuery(q -> q.sort(s -> field.apply(s).desc()));

    // when
    final var sort = transformRequest(request);

    // then the requested field comes first, and the case key breaks the ties
    assertThat(sort.getFirst().field().field()).isEqualTo(documentField);
    assertThat(sort.getFirst().field().order()).isEqualTo(SortOrder.DESC);
  }

  @Test
  void shouldSortByTheCaseKeyAscendingWhenNoSortIsGiven() {
    // given
    final var request = SearchQueryBuilders.caseSearchQuery(q -> q);

    // when
    final var sort = transformRequest(request);

    // then the default of the transformer is a key field that the case index does not have
    assertThat(sort).hasSize(1);
    assertThat(sort.getFirst().field().field()).isEqualTo(CaseTemplate.CASE_KEY);
    assertThat(sort.getFirst().field().order()).isEqualTo(SortOrder.ASC);
  }

  @Test
  void shouldRejectAnUnknownSortField() {
    // given
    final var transformer =
        ServiceTransformers.newInstance(new IndexDescriptors("", true))
            .getFieldSortingTransformer(CaseSort.class);

    // when / then
    assertThatThrownBy(() -> transformer.apply("unknownField"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("unknownField");
  }
}
