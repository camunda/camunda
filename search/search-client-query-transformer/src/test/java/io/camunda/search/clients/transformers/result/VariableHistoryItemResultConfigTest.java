/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.result;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.query.SearchQueryBuilders;
import org.junit.jupiter.api.Test;

public class VariableHistoryItemResultConfigTest extends AbstractResultConfigTest {

  @Test
  public void shouldSourceConfigIncludeFullValue() {
    // when
    final var source =
        transformRequest(
            SearchQueryBuilders.variableHistoryItemSearchQuery(
                q -> q.resultConfig(r -> r.includeFullValue(true))));

    // then
    assertThat(source.sourceFilter().excludes()).isNull();
    assertThat(source.sourceFilter().includes()).isNull();
  }

  @Test
  public void shouldSourceConfigExcludeFullValue() {
    // when
    final var source =
        transformRequest(
            SearchQueryBuilders.variableHistoryItemSearchQuery(
                q -> q.resultConfig(r -> r.includeFullValue(false))));

    // then
    assertThat(source.sourceFilter().excludes()).containsExactly("fullValue");
    assertThat(source.sourceFilter().includes()).isNull();
  }

  @Test
  public void shouldExcludeFullValueByDefault() {
    // when
    final var source = transformRequest(SearchQueryBuilders.variableHistoryItemSearchQuery(q -> q));

    // then
    assertThat(source.sourceFilter().excludes()).containsExactly("fullValue");
  }
}
