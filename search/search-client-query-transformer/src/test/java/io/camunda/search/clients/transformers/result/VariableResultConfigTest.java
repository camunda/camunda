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

public class VariableResultConfigTest extends AbstractResultConfigTest {

  @Test
  public void shouldNotFilterTheSourceByDefault() {
    // when
    final var source = transformRequest(SearchQueryBuilders.variableSearchQuery(q -> q));

    // then existing variable searches keep reading the whole document, fullValue included
    assertThat(source).isNull();
  }

  @Test
  public void shouldNotFilterTheSourceWhenIncludingTheFullValue() {
    // when
    final var source =
        transformRequest(
            SearchQueryBuilders.variableSearchQuery(
                q -> q.resultConfig(r -> r.includeFullValue(true))));

    // then
    assertThat(source).isNull();
  }

  @Test
  public void shouldExcludeTheFullValueFromTheSource() {
    // when
    final var source =
        transformRequest(
            SearchQueryBuilders.variableSearchQuery(
                q -> q.resultConfig(r -> r.includeFullValue(false))));

    // then only the stored preview is read
    assertThat(source.sourceFilter().excludes()).containsExactly("fullValue");
    assertThat(source.sourceFilter().includes()).isNull();
  }
}
