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
import io.camunda.search.clients.query.SearchHasChildQuery;
import io.camunda.search.clients.query.SearchQuery;
import io.camunda.search.clients.query.SearchQueryOption;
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

class CaseFilterTransformerTest extends AbstractTransformerTest {

  @Test
  void shouldOnlyQueryTheCaseDocumentsWithoutAFilter() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f);

    // when
    final var searchQuery = transformQuery(filter);

    // then the index also holds the stages, which are never a case
    assertThat(searchQuery.queryOption())
        .isInstanceOfSatisfying(
            SearchTermQuery.class,
            t -> {
              assertThat(t.field()).isEqualTo("join");
              assertThat(t.value().stringValue()).isEqualTo("case");
            });
  }

  @Test
  void shouldQueryByCaseKey() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.caseKeys(100L));

    // when
    final var searchQuery = transformQuery(filter);

    // then
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            clause ->
                assertThat(clause)
                    .isInstanceOfSatisfying(
                        SearchTermQuery.class,
                        t -> {
                          assertThat(t.field()).isEqualTo("caseKey");
                          assertThat(t.value().longValue()).isEqualTo(100L);
                        }));
  }

  @Test
  void shouldQueryByProcessInstanceKey() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.processInstanceKeys(200L));

    // when
    final var searchQuery = transformQuery(filter);

    // then
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            clause ->
                assertThat(clause)
                    .isInstanceOfSatisfying(
                        SearchTermQuery.class,
                        t -> {
                          assertThat(t.field()).isEqualTo("processInstanceKey");
                          assertThat(t.value().longValue()).isEqualTo(200L);
                        }));
  }

  @Test
  void shouldQueryByProcessDefinitionId() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.processDefinitionIds("claimProcess"));

    // when
    final var searchQuery = transformQuery(filter);

    // then
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            clause ->
                assertThat(clause)
                    .isInstanceOfSatisfying(
                        SearchTermQuery.class,
                        t -> {
                          assertThat(t.field()).isEqualTo("processDefinitionId");
                          assertThat(t.value().stringValue()).isEqualTo("claimProcess");
                        }));
  }

  @Test
  void shouldQueryByBusinessId() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.businessIds("claim-42"));

    // when
    final var searchQuery = transformQuery(filter);

    // then
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            clause ->
                assertThat(clause)
                    .isInstanceOfSatisfying(
                        SearchTermQuery.class,
                        t -> {
                          assertThat(t.field()).isEqualTo("businessId");
                          assertThat(t.value().stringValue()).isEqualTo("claim-42");
                        }));
  }

  @Test
  void shouldQueryByTitle() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.titles("Claim of Jane"));

    // when
    final var searchQuery = transformQuery(filter);

    // then
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            clause ->
                assertThat(clause)
                    .isInstanceOfSatisfying(
                        SearchTermQuery.class,
                        t -> {
                          assertThat(t.field()).isEqualTo("title");
                          assertThat(t.value().stringValue()).isEqualTo("Claim of Jane");
                        }));
  }

  @Test
  void shouldQueryByState() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.states("SUSPENDED"));

    // when
    final var searchQuery = transformQuery(filter);

    // then
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            clause ->
                assertThat(clause)
                    .isInstanceOfSatisfying(
                        SearchTermQuery.class,
                        t -> {
                          assertThat(t.field()).isEqualTo("state");
                          assertThat(t.value().stringValue()).isEqualTo("SUSPENDED");
                        }));
  }

  @Test
  void shouldQueryByTenantId() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.tenantIds("tenant-a"));

    // when
    final var searchQuery = transformQuery(filter);

    // then
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            clause ->
                assertThat(clause)
                    .isInstanceOfSatisfying(
                        SearchTermQuery.class,
                        t -> {
                          assertThat(t.field()).isEqualTo("tenantId");
                          assertThat(t.value().stringValue()).isEqualTo("tenant-a");
                        }));
  }

  @Test
  void shouldMatchTheElementIdAndTheStateOfAStageInOneHasChildQuery() {
    // given
    final var filter =
        FilterBuilders.caseFilter(f -> f.stages(s -> s.elementIds("review").states("ACTIVE")));

    // when
    final var searchQuery = transformQuery(filter);

    // then both have to match on the same stage, so they sit inside one has_child query
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(clause -> assertHasChildStage(clause, "review", "ACTIVE"));
  }

  @Test
  void shouldQueryOnlyTheElementIdOfAStageWithoutAState() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.stages(s -> s.elementIds("review")));

    // when
    final var searchQuery = transformQuery(filter);

    // then
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            clause ->
                assertThat(clause)
                    .isInstanceOfSatisfying(
                        SearchHasChildQuery.class,
                        child -> {
                          assertThat(child.type()).isEqualTo("stage");
                          assertTerm(child.query().queryOption(), "elementId", "review");
                        }));
  }

  @Test
  void shouldMatchSeparateStageFiltersWithSeparateHasChildQueries() {
    // given
    final var filter =
        FilterBuilders.caseFilter(
            f ->
                f.stages(s -> s.elementIds("intake").states("COMPLETED"))
                    .stages(s -> s.elementIds("review").states("ACTIVE")));

    // when
    final var searchQuery = transformQuery(filter);

    // then the stage filters are and-ed, and each may be matched by a different stage
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            first -> assertHasChildStage(first, "intake", "COMPLETED"),
            second -> assertHasChildStage(second, "review", "ACTIVE"));
  }

  @Test
  void shouldSkipAStageFilterWithoutOperations() {
    // given
    final var filter = FilterBuilders.caseFilter(f -> f.caseKeys(100L).stages(s -> s));

    // when
    final var searchQuery = transformQuery(filter);

    // then the empty stage filter does not narrow the search, and is not an empty has_child query
    assertThat(caseClauses(searchQuery))
        .satisfiesExactly(
            clause ->
                assertThat(clause)
                    .isInstanceOfSatisfying(
                        SearchTermQuery.class, t -> assertThat(t.field()).isEqualTo("caseKey")));
  }

  @Test
  void shouldQueryProcessDefinitionIdForTheReadAuthorization() {
    // given
    final var authorization =
        RequiredAuthorization.of(
            a -> a.processDefinition().readProcessInstance().resourceIds(List.of("P1", "P2")));
    final var resourceAccessChecks =
        ResourceAccessChecks.of(AuthorizationCheck.enabled(authorization), TenantCheck.disabled());

    // when
    final var searchQuery = transformQuery(FilterBuilders.caseFilter(f -> f), resourceAccessChecks);

    // then
    assertThat(searchQuery.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            bool ->
                assertThat(bool.must())
                    .extracting(SearchQuery::queryOption)
                    .satisfiesExactly(
                        join -> assertTerm(join, "join", "case"),
                        authorizationQuery ->
                            assertThat(authorizationQuery)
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
                                    })));
  }

  @Test
  void shouldQueryTenantIdForTheTenantCheck() {
    // given
    final var resourceAccessChecks =
        ResourceAccessChecks.of(
            AuthorizationCheck.disabled(), TenantCheck.enabled(List.of("A", "B")));

    // when
    final var searchQuery = transformQuery(FilterBuilders.caseFilter(f -> f), resourceAccessChecks);

    // then
    assertThat(searchQuery.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            bool ->
                assertThat(bool.must())
                    .extracting(SearchQuery::queryOption)
                    .satisfiesExactly(
                        join -> assertTerm(join, "join", "case"),
                        tenantQuery ->
                            assertThat(tenantQuery)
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

  /**
   * The clauses of the filter after the one that limits the query to the case documents, which is
   * asserted here, so that the tests only state what is special to them.
   */
  private static List<SearchQueryOption> caseClauses(final SearchQuery searchQuery) {
    assertThat(searchQuery.queryOption()).isInstanceOf(SearchBoolQuery.class);
    final var must =
        ((SearchBoolQuery) searchQuery.queryOption())
            .must().stream().map(SearchQuery::queryOption).toList();
    assertTerm(must.get(0), "join", "case");
    return must.subList(1, must.size());
  }

  private static void assertHasChildStage(
      final Object option, final String expectedElementId, final String expectedState) {
    assertThat(option)
        .isInstanceOfSatisfying(
            SearchHasChildQuery.class,
            child -> {
              assertThat(child.type()).isEqualTo("stage");
              assertThat(child.query().queryOption())
                  .isInstanceOfSatisfying(
                      SearchBoolQuery.class,
                      bool ->
                          assertThat(bool.must())
                              .extracting(SearchQuery::queryOption)
                              .satisfiesExactly(
                                  element -> assertTerm(element, "elementId", expectedElementId),
                                  state -> assertTerm(state, "state", expectedState)));
            });
  }

  private static void assertTerm(
      final Object option, final String expectedField, final String expectedValue) {
    assertThat(option)
        .isInstanceOfSatisfying(
            SearchTermQuery.class,
            t -> {
              assertThat(t.field()).isEqualTo(expectedField);
              assertThat(t.value().stringValue()).isEqualTo(expectedValue);
            });
  }
}
