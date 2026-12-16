/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.filter;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.clients.query.SearchBoolQuery;
import io.camunda.search.clients.query.SearchHasParentQuery;
import io.camunda.search.clients.query.SearchQuery;
import io.camunda.search.clients.query.SearchTermQuery;
import io.camunda.search.clients.query.SearchTermsQuery;
import io.camunda.search.clients.types.TypedValue;
import io.camunda.search.filter.FilterBuilders;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.authz.AuthorizationCheck;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.security.core.authz.TenantCheck;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import java.util.List;
import org.junit.jupiter.api.Test;

class CaseStageQueryFilterTransformerTest extends AbstractTransformerTest {

  @Test
  void shouldQueryTheStagesOfACase() {
    // given
    final var filter = FilterBuilders.caseStageQuery(f -> f.caseKeys(100L));

    // when
    final var searchQuery = transformQuery(filter);

    // then the index also holds the cases, so the query is limited to the stage documents
    assertThat(searchQuery.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            bool ->
                assertThat(bool.must())
                    .extracting(SearchQuery::queryOption)
                    .satisfiesExactly(
                        join ->
                            assertThat(join)
                                .isInstanceOfSatisfying(
                                    SearchTermQuery.class,
                                    t -> {
                                      assertThat(t.field()).isEqualTo("join");
                                      assertThat(t.value().stringValue()).isEqualTo("stage");
                                    }),
                        caseKey ->
                            assertThat(caseKey)
                                .isInstanceOfSatisfying(
                                    SearchTermQuery.class,
                                    t -> {
                                      assertThat(t.field()).isEqualTo("caseKey");
                                      assertThat(t.value().longValue()).isEqualTo(100L);
                                    })));
  }

  @Test
  void shouldOnlyLimitTheQueryToTheStageDocumentsWithoutACaseKey() {
    // given
    final var filter = FilterBuilders.caseStageQuery(f -> f);

    // when
    final var searchQuery = transformQuery(filter);

    // then a missing case key must not turn into a query for the case documents
    assertThat(searchQuery.queryOption())
        .isInstanceOfSatisfying(
            SearchTermQuery.class,
            t -> {
              assertThat(t.field()).isEqualTo("join");
              assertThat(t.value().stringValue()).isEqualTo("stage");
            });
  }

  @Test
  void shouldApplyTheAuthorizationOfTheCaseThroughItsParent() {
    // given
    final var authorization =
        RequiredAuthorization.of(
            a -> a.processDefinition().readProcessInstance().resourceIds(List.of("P1", "P2")));
    final var resourceAccessChecks =
        ResourceAccessChecks.of(AuthorizationCheck.enabled(authorization), TenantCheck.disabled());

    // when
    final var searchQuery =
        transformQuery(FilterBuilders.caseStageQuery(f -> f.caseKeys(100L)), resourceAccessChecks);

    // then
    assertThat(searchQuery.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            bool ->
                assertThat(bool.must())
                    .extracting(SearchQuery::queryOption)
                    .anySatisfy(
                        option ->
                            assertThat(option)
                                .isInstanceOfSatisfying(
                                    SearchHasParentQuery.class,
                                    parent -> {
                                      assertThat(parent.parentType()).isEqualTo("case");
                                      assertThat(parent.query().queryOption())
                                          .isInstanceOfSatisfying(
                                              SearchTermsQuery.class,
                                              t -> {
                                                assertThat(t.field())
                                                    .isEqualTo(CaseTemplate.PROCESS_DEFINITION_ID);
                                                assertThat(
                                                        t.values().stream()
                                                            .map(TypedValue::stringValue)
                                                            .toList())
                                                    .containsExactlyInAnyOrder("P1", "P2");
                                              });
                                    })));
  }

  @Test
  void shouldApplyTheTenantCheck() {
    // given
    final var resourceAccessChecks =
        ResourceAccessChecks.of(
            AuthorizationCheck.disabled(), TenantCheck.enabled(List.of("A", "B")));

    // when
    final var searchQuery =
        transformQuery(FilterBuilders.caseStageQuery(f -> f.caseKeys(100L)), resourceAccessChecks);

    // then
    assertThat(searchQuery.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            bool ->
                assertThat(bool.must())
                    .extracting(SearchQuery::queryOption)
                    .anySatisfy(
                        option ->
                            assertThat(option)
                                .isInstanceOfSatisfying(
                                    SearchTermsQuery.class,
                                    t -> {
                                      assertThat(t.field()).isEqualTo(CaseTemplate.TENANT_ID);
                                      assertThat(
                                              t.values().stream()
                                                  .map(TypedValue::stringValue)
                                                  .toList())
                                          .containsExactlyInAnyOrder("A", "B");
                                    })));
  }
}
