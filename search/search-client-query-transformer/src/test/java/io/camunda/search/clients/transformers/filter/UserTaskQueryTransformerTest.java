/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.clients.transformers.filter;

import static io.camunda.search.filter.Operation.eq;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.search.clients.query.SearchBoolQuery;
import io.camunda.search.clients.query.SearchExistsQuery;
import io.camunda.search.clients.query.SearchHasChildQuery;
import io.camunda.search.clients.query.SearchHasParentQuery;
import io.camunda.search.clients.query.SearchMatchNoneQuery;
import io.camunda.search.clients.query.SearchQuery;
import io.camunda.search.clients.query.SearchQueryOption;
import io.camunda.search.clients.query.SearchRangeQuery;
import io.camunda.search.clients.query.SearchTermQuery;
import io.camunda.search.clients.query.SearchTermsQuery;
import io.camunda.search.clients.query.SearchWildcardQuery;
import io.camunda.search.clients.types.TypedValue;
import io.camunda.search.filter.FilterBuilders;
import io.camunda.search.filter.Operation;
import io.camunda.search.filter.UntypedOperation;
import io.camunda.search.filter.UserTaskFilter;
import io.camunda.search.filter.UserTaskFilter.Builder;
import io.camunda.search.filter.VariableValueFilter;
import io.camunda.search.query.SearchQueryBuilders;
import io.camunda.security.api.model.CamundaAuthentication;
import io.camunda.security.core.auth.RequiredAuthorization;
import io.camunda.security.core.auth.condition.AuthorizationConditions;
import io.camunda.security.core.authz.AuthorizationCheck;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.security.core.authz.TenantCheck;
import io.camunda.webapps.schema.descriptors.template.TaskTemplate;
import io.camunda.webapps.schema.entities.usertask.TaskJoinRelationship.TaskJoinRelationshipType;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

public class UserTaskQueryTransformerTest extends AbstractTransformerTest {

  @Test
  public void shouldQueryOnlyByUserTasks() {
    // given
    final UserTaskFilter filter = new Builder().build();

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final SearchQueryOption queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) -> {
              assertThat(boolQuery.must())
                  .anySatisfy(
                      query -> assertExistsQuery(query.queryOption(), "flowNodeInstanceId"));
            });

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(
                  t.must().get(1).queryOption(), "implementation", "ZEEBE_USER_TASK");
            });
  }

  @Test
  public void shouldQueryByUserTaskKey() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.userTaskKeys(4503599627370497L));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "key", 4503599627370497L);
            });
  }

  @Test
  public void shouldQueryByTaskState() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.states("CREATED"));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "state", "CREATED");
            });
  }

  static Stream<Arguments> provideNameOperations() {
    return Stream.of(
        nameOperationCase(
            Operation.eq("myTask"), query -> assertSearchTermQuery(query, "name", "myTask")),
        nameOperationCase(
            Operation.neq("otherTask"),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertSearchTermQuery(mustNotQuery, "name", "otherTask")))),
        nameOperationCase(Operation.exists(true), query -> assertExistsQuery(query, "name")),
        nameOperationCase(
            Operation.exists(false),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery -> assertExistsQuery(mustNotQuery, "name")))),
        nameOperationCase(
            Operation.in("task1", "task2"),
            query -> assertSearchTermsQuery(query, "name", "task1", "task2")),
        nameOperationCase(
            Operation.like("my*"),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchWildcardQuery.class,
                        wildcardQuery -> {
                          assertThat(wildcardQuery.field()).isEqualTo("name");
                          assertThat(wildcardQuery.value()).isEqualTo("my*");
                        })));
  }

  private static Arguments nameOperationCase(
      final Operation<String> operation, final Consumer<SearchQueryOption> queryAssertion) {
    return Arguments.of(operation, queryAssertion);
  }

  @ParameterizedTest(name = "[{index}] should map {0}")
  @MethodSource("provideNameOperations")
  @DisplayName("Should transform name operations into correct search query")
  void shouldTransformNameOperationsToSearchQuery(
      final Operation<String> operation, final Consumer<SearchQueryOption> queryAssertion) {

    // given
    final var filter = FilterBuilders.userTask(f -> f.nameOperations(operation));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            boolQuery -> queryAssertion.accept(boolQuery.must().getFirst().queryOption()));
  }

  static Stream<Arguments> provideDisplayNameOperations() {
    return Stream.of(
        nameOperationCase(
            Operation.like("Review*"),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchWildcardQuery.class,
                        wildcardQuery -> {
                          assertThat(wildcardQuery.field()).isEqualTo("displayName");
                          assertThat(wildcardQuery.value()).isEqualTo("Review*");
                        })),
        nameOperationCase(
            Operation.exists(false),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertExistsQuery(mustNotQuery, "displayName")))));
  }

  @ParameterizedTest(name = "[{index}] should map {0}")
  @MethodSource("provideDisplayNameOperations")
  @DisplayName("Should transform display name operations into correct search query")
  void shouldTransformDisplayNameOperationsToSearchQuery(
      final Operation<String> operation, final Consumer<SearchQueryOption> queryAssertion) {

    // given
    final var filter = FilterBuilders.userTask(f -> f.displayNameOperations(operation));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            boolQuery -> queryAssertion.accept(boolQuery.must().getFirst().queryOption()));
  }

  static Stream<Arguments> provideStateOperations() {
    return Stream.of(
        stateOperationCase(
            Operation.eq("CREATED"), query -> assertSearchTermQuery(query, "state", "CREATED")),
        stateOperationCase(
            Operation.neq("COMPLETED"),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertSearchTermQuery(
                                            mustNotQuery, "state", "COMPLETED")))),
        stateOperationCase(Operation.exists(true), query -> assertExistsQuery(query, "state")),
        stateOperationCase(
            Operation.exists(false),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery -> assertExistsQuery(mustNotQuery, "state")))),
        stateOperationCase(
            Operation.in("CREATING", "UPDATING"),
            query -> assertSearchTermsQuery(query, "state", "CREATING", "UPDATING")),
        stateOperationCase(
            Operation.like("CREAT*"),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchWildcardQuery.class,
                        wildcardQuery -> {
                          assertThat(wildcardQuery.field()).isEqualTo("state");
                          assertThat(wildcardQuery.value()).isEqualTo("CREAT*");
                        })));
  }

  private static Arguments stateOperationCase(
      final Operation<String> operation, final Consumer<SearchQueryOption> queryAssertion) {
    return Arguments.of(operation, queryAssertion);
  }

  @ParameterizedTest(name = "[{index}] should map {0}")
  @MethodSource("provideStateOperations")
  @DisplayName("Should transform state operations into correct search query")
  void shouldTransformStateOperationsToSearchQuery(
      final Operation<String> operation, final Consumer<SearchQueryOption> queryAssertion) {

    // given
    final var filter = FilterBuilders.userTask(f -> f.stateOperations(operation));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            boolQuery -> queryAssertion.accept(boolQuery.must().getFirst().queryOption()));
  }

  @Test
  public void shouldQueryByAssignee() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.assignees("assignee1"));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "assignee", "assignee1");
            });
  }

  @Test
  public void shouldQueryByCreationDateIn() {
    // given
    final var first = OffsetDateTime.parse("2024-01-01T10:15:30.123Z");
    final var second = OffsetDateTime.parse("2024-01-02T08:00:00+02:00");
    final var filter =
        FilterBuilders.userTask(f -> f.creationDateOperations(Operation.in(first, second)));

    // when
    final var searchRequest = transformQuery(filter);

    // then each value is formatted the way EQUALS formats it
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            boolQuery ->
                assertSearchTermsQuery(
                    boolQuery.must().getFirst().queryOption(),
                    TaskTemplate.CREATION_TIME,
                    "2024-01-01T10:15:30.123+0000",
                    "2024-01-02T08:00:00.000+0200"));
  }

  @Test
  public void shouldQueryByDueDateInTogetherWithRange() {
    // given
    final var first = OffsetDateTime.parse("2024-03-01T00:00:00Z");
    final var second = OffsetDateTime.parse("2024-03-02T00:00:00Z");
    final var filter =
        FilterBuilders.userTask(
            f ->
                f.dueDateOperations(
                    Operation.in(first, second),
                    Operation.gte(OffsetDateTime.parse("2024-01-01T00:00:00Z"))));

    // when
    final var searchRequest = transformQuery(filter);

    // then the IN clause and the range clause are both kept
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            boolQuery -> {
              final var clauses = boolQuery.must().stream().map(SearchQuery::queryOption).toList();
              assertThat(clauses)
                  .anySatisfy(
                      clause ->
                          assertSearchTermsQuery(
                              clause,
                              TaskTemplate.DUE_DATE,
                              "2024-03-01T00:00:00.000+0000",
                              "2024-03-02T00:00:00.000+0000"))
                  .anySatisfy(
                      clause ->
                          assertThat(clause)
                              .isInstanceOfSatisfying(
                                  SearchRangeQuery.class,
                                  range ->
                                      assertThat(range.field()).isEqualTo(TaskTemplate.DUE_DATE)));
            });
  }

  @Test
  public void shouldQueryBySuspendedUserTasks() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.isSuspended(true));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "isSuspended", true);
            });
  }

  @Test
  public void shouldQueryByNotSuspendedUserTasksIncludingMissingField() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.isSuspended(false));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              // user tasks indexed before the field existed have no value and read as not suspended
              assertThat(t.must().get(0).queryOption())
                  .isInstanceOfSatisfying(
                      SearchBoolQuery.class,
                      (orQuery) -> {
                        assertThat(orQuery.should()).hasSize(2);
                        assertSearchTermQuery(
                            orQuery.should().get(0).queryOption(), "isSuspended", false);
                        assertThat(orQuery.should().get(1).queryOption())
                            .isInstanceOfSatisfying(
                                SearchBoolQuery.class,
                                (notQuery) ->
                                    assertThat(notQuery.mustNot())
                                        .singleElement()
                                        .extracting(SearchQuery::queryOption)
                                        .satisfies(
                                            (mustNotQuery) ->
                                                assertExistsQuery(mustNotQuery, "isSuspended")));
                      });
            });
  }

  @Test
  public void shouldQueryByTenantId() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.tenantIds("tenant1"));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    searchRequest.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "tenantId", "tenant1");
            });
  }

  @Test
  public void shouldQueryByProcessInstanceKey() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.processInstanceKeys(12345L));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "processInstanceId", 12345L);
            });
  }

  @Test
  public void shouldQueryByRootProcessInstanceKey() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.rootProcessInstanceKeys(12345L));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) ->
                assertSearchTermQuery(
                    t.must().get(0).queryOption(), "rootProcessInstanceKey", 12345L));
  }

  @Test
  public void shouldQueryByAnyOfRootProcessInstanceKeys() {
    // given
    final var filter =
        FilterBuilders.userTask(
            (f) -> f.rootProcessInstanceKeyOperations(Operation.in(12345L, 67890L)));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) ->
                assertSearchTermsQuery(
                    t.must().get(0).queryOption(), "rootProcessInstanceKey", 12345L, 67890L));
  }

  @Test
  public void shouldRequireRootProcessInstanceKeyToExistForNotEquals() {
    // given
    final var filter =
        FilterBuilders.userTask((f) -> f.rootProcessInstanceKeyOperations(Operation.neq(12345L)));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertThat(t.must()).hasSize(4);
              assertThat(t.must().get(0).queryOption())
                  .isInstanceOfSatisfying(
                      SearchBoolQuery.class,
                      notQuery ->
                          assertThat(notQuery.mustNot())
                              .singleElement()
                              .satisfies(
                                  mustNot ->
                                      assertSearchTermQuery(
                                          mustNot.queryOption(),
                                          "rootProcessInstanceKey",
                                          12345L)));
              assertExistsQuery(t.must().get(1).queryOption(), "rootProcessInstanceKey");
            });
  }

  @Test
  public void shouldRequireRootProcessInstanceKeyToExistForNotIn() {
    // given
    final var filter =
        FilterBuilders.userTask(
            (f) -> f.rootProcessInstanceKeyOperations(Operation.notIn(12345L, 67890L)));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertThat(t.must()).hasSize(4);
              assertThat(t.must().get(0).queryOption())
                  .isInstanceOfSatisfying(
                      SearchBoolQuery.class,
                      notQuery ->
                          assertThat(notQuery.mustNot())
                              .singleElement()
                              .satisfies(
                                  mustNot ->
                                      assertSearchTermsQuery(
                                          mustNot.queryOption(),
                                          "rootProcessInstanceKey",
                                          12345L,
                                          67890L)));
              assertExistsQuery(t.must().get(1).queryOption(), "rootProcessInstanceKey");
            });
  }

  @Test
  public void shouldNotAddExistsClauseForExplicitRootProcessInstanceKeyNotExists() {
    // given
    final var filter =
        FilterBuilders.userTask((f) -> f.rootProcessInstanceKeyOperations(Operation.exists(false)));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertThat(t.must()).hasSize(3);
              assertThat(t.must().get(0).queryOption())
                  .isInstanceOfSatisfying(
                      SearchBoolQuery.class,
                      notQuery ->
                          assertThat(notQuery.mustNot())
                              .singleElement()
                              .satisfies(
                                  mustNot ->
                                      assertExistsQuery(
                                          mustNot.queryOption(), "rootProcessInstanceKey")));
            });
  }

  @Test
  public void shouldNotAddExistsClauseForPositiveRootProcessInstanceKeyEquals() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.rootProcessInstanceKeys(12345L));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertThat(t.must()).hasSize(3);
              assertSearchTermQuery(
                  t.must().get(0).queryOption(), "rootProcessInstanceKey", 12345L);
            });
  }

  @Test
  public void shouldQueryByProcessDefinitionKey() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.processDefinitionKeys(123L));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "processDefinitionId", 123L);
            });
  }

  @Test
  public void shouldQueryByProcessDefinitionIds() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.processDefinitionIds("bpmnProcess1"));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "bpmnProcessId", "bpmnProcess1");
            });
  }

  static Stream<Arguments> provideProcessDefinitionIdOperations() {
    return Stream.of(
        processDefinitionIdCase(
            Operation.eq("proc-1"),
            query -> assertSearchTermQuery(query, "bpmnProcessId", "proc-1")),
        processDefinitionIdCase(
            Operation.neq("proc-1"),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertSearchTermQuery(
                                            mustNotQuery, "bpmnProcessId", "proc-1")))),
        processDefinitionIdCase(
            Operation.exists(true), query -> assertExistsQuery(query, "bpmnProcessId")),
        processDefinitionIdCase(
            Operation.exists(false),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertExistsQuery(mustNotQuery, "bpmnProcessId")))),
        processDefinitionIdCase(
            Operation.in("proc-1", "proc-2"),
            query -> assertSearchTermsQuery(query, "bpmnProcessId", "proc-1", "proc-2")),
        processDefinitionIdCase(
            Operation.notIn("proc-1", "proc-2"),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertSearchTermsQuery(
                                            mustNotQuery, "bpmnProcessId", "proc-1", "proc-2")))),
        processDefinitionIdCase(
            Operation.like("proc*"),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchWildcardQuery.class,
                        wildcardQuery -> {
                          assertThat(wildcardQuery.field()).isEqualTo("bpmnProcessId");
                          assertThat(wildcardQuery.value()).isEqualTo("proc*");
                        })));
  }

  private static Arguments processDefinitionIdCase(
      final Operation<String> operation, final Consumer<SearchQueryOption> queryAssertion) {
    return Arguments.of(operation, queryAssertion);
  }

  @ParameterizedTest(name = "[{index}] should map {0}")
  @MethodSource("provideProcessDefinitionIdOperations")
  @DisplayName("Should transform processDefinitionId operations into correct search query")
  void shouldTransformProcessDefinitionIdOperationsToSearchQuery(
      final Operation<String> operation, final Consumer<SearchQueryOption> queryAssertion) {
    // given
    final var filter = FilterBuilders.userTask(f -> f.processDefinitionIdOperations(operation));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            boolQuery -> queryAssertion.accept(boolQuery.must().getFirst().queryOption()));
  }

  static Stream<Arguments> provideProcessDefinitionKeyOperations() {
    return Stream.of(
        processDefinitionKeyCase(
            Operation.eq(123L), query -> assertSearchTermQuery(query, "processDefinitionId", 123L)),
        processDefinitionKeyCase(
            Operation.neq(456L),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertSearchTermQuery(
                                            mustNotQuery, "processDefinitionId", 456L)))),
        processDefinitionKeyCase(
            Operation.exists(true), query -> assertExistsQuery(query, "processDefinitionId")),
        processDefinitionKeyCase(
            Operation.exists(false),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertExistsQuery(mustNotQuery, "processDefinitionId")))),
        processDefinitionKeyCase(
            Operation.in(123L, 456L),
            query -> assertSearchTermsQuery(query, "processDefinitionId", 123L, 456L)),
        processDefinitionKeyCase(
            Operation.notIn(123L, 456L),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertSearchTermsQuery(
                                            mustNotQuery, "processDefinitionId", 123L, 456L)))));
  }

  private static Arguments processDefinitionKeyCase(
      final Operation<Long> operation, final Consumer<SearchQueryOption> queryAssertion) {
    return Arguments.of(operation, queryAssertion);
  }

  @ParameterizedTest(name = "[{index}] should map {0}")
  @MethodSource("provideProcessDefinitionKeyOperations")
  @DisplayName("Should transform processDefinitionKey operations into correct search query")
  void shouldTransformProcessDefinitionKeyOperationsToSearchQuery(
      final Operation<Long> operation, final Consumer<SearchQueryOption> queryAssertion) {
    // given
    final var filter = FilterBuilders.userTask(f -> f.processDefinitionKeyOperations(operation));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            boolQuery -> queryAssertion.accept(boolQuery.must().getFirst().queryOption()));
  }

  static Stream<Arguments> provideProcessInstanceKeyOperations() {
    return Stream.of(
        processInstanceKeyCase(
            Operation.eq(12345L),
            query -> assertSearchTermQuery(query, "processInstanceId", 12345L)),
        processInstanceKeyCase(
            Operation.neq(67890L),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertSearchTermQuery(
                                            mustNotQuery, "processInstanceId", 67890L)))),
        processInstanceKeyCase(
            Operation.exists(true), query -> assertExistsQuery(query, "processInstanceId")),
        processInstanceKeyCase(
            Operation.exists(false),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertExistsQuery(mustNotQuery, "processInstanceId")))),
        processInstanceKeyCase(
            Operation.in(12345L, 67890L),
            query -> assertSearchTermsQuery(query, "processInstanceId", 12345L, 67890L)),
        processInstanceKeyCase(
            Operation.notIn(12345L, 67890L),
            query ->
                assertThat(query)
                    .isInstanceOfSatisfying(
                        SearchBoolQuery.class,
                        boolQuery ->
                            assertThat(boolQuery.mustNot())
                                .singleElement()
                                .extracting(SearchQuery::queryOption)
                                .satisfies(
                                    mustNotQuery ->
                                        assertSearchTermsQuery(
                                            mustNotQuery, "processInstanceId", 12345L, 67890L)))));
  }

  private static Arguments processInstanceKeyCase(
      final Operation<Long> operation, final Consumer<SearchQueryOption> queryAssertion) {
    return Arguments.of(operation, queryAssertion);
  }

  @ParameterizedTest(name = "[{index}] should map {0}")
  @MethodSource("provideProcessInstanceKeyOperations")
  @DisplayName("Should transform processInstanceKey operations into correct search query")
  void shouldTransformProcessInstanceKeyOperationsToSearchQuery(
      final Operation<Long> operation, final Consumer<SearchQueryOption> queryAssertion) {
    // given
    final var filter = FilterBuilders.userTask(f -> f.processInstanceKeyOperations(operation));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            boolQuery -> queryAssertion.accept(boolQuery.must().getFirst().queryOption()));
  }

  @Test
  public void shouldQueryByCandidateUsers() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.candidateUsers("candidateUser1"));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(
                  t.must().get(0).queryOption(), "candidateUsers", "candidateUser1");
            });
  }

  @Test
  public void shouldQueryByElementInstanceKey() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.elementInstanceKeys(12345L));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "flowNodeInstanceId", 12345L);
            });
  }

  @Test
  public void shouldQueryByCandidateGroups() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.candidateGroups("candidateGroup1"));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(
                  t.must().get(0).queryOption(), "candidateGroups", "candidateGroup1");
            });
  }

  @Test
  public void shouldQueryByBusinessId() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.businessIds("businessId1"));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "businessId", "businessId1");
            });
  }

  @Test
  public void shouldQueryByDisplayName() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.displayNames("Review order 42"));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(
                  t.must().get(0).queryOption(), "displayName", "Review order 42");
            });
  }

  @Test
  public void shouldNotAddDisplayNameClauseWhenUnset() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.states("CREATED"));

    // when
    final var searchRequest = transformQuery(filter);

    // then - only the state clause and the two always-on clauses, no displayName clause
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            t -> {
              assertSearchTermQuery(t.must().get(0).queryOption(), "state", "CREATED");
              assertThat(t.must())
                  .map(SearchQuery::queryOption)
                  .filteredOn(SearchTermQuery.class::isInstance)
                  .map(SearchTermQuery.class::cast)
                  .extracting(SearchTermQuery::field)
                  .doesNotContain("displayName");
            });
  }

  @Test
  public void shouldRequireDisplayNameToExistForNotEquals() {
    // given
    final var filter =
        FilterBuilders.userTask((f) -> f.displayNameOperations(Operation.neq("Review order 42")));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertThat(t.must()).hasSize(4);
              assertThat(t.must().get(0).queryOption())
                  .isInstanceOfSatisfying(
                      SearchBoolQuery.class,
                      notQuery ->
                          assertThat(notQuery.mustNot())
                              .singleElement()
                              .satisfies(
                                  mustNot ->
                                      assertSearchTermQuery(
                                          mustNot.queryOption(),
                                          "displayName",
                                          "Review order 42")));
              assertExistsQuery(t.must().get(1).queryOption(), "displayName");
            });
  }

  @Test
  public void shouldRequireDisplayNameToExistForNotIn() {
    // given
    final var filter =
        FilterBuilders.userTask(
            (f) -> f.displayNameOperations(Operation.notIn("Review order 42", "Review order 43")));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertThat(t.must()).hasSize(4);
              assertThat(t.must().get(0).queryOption())
                  .isInstanceOfSatisfying(
                      SearchBoolQuery.class,
                      notQuery ->
                          assertThat(notQuery.mustNot())
                              .singleElement()
                              .satisfies(
                                  mustNot ->
                                      assertSearchTermsQuery(
                                          mustNot.queryOption(),
                                          "displayName",
                                          "Review order 42",
                                          "Review order 43")));
              assertExistsQuery(t.must().get(1).queryOption(), "displayName");
            });
  }

  @Test
  public void shouldNotAddExistsClauseForDisplayNameEquals() {
    // given
    final var filter = FilterBuilders.userTask((f) -> f.displayNames("Review order 42"));

    // when
    final var searchRequest = transformQuery(filter);

    // then - the term clause and the two always-on clauses, no exists clause
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertThat(t.must()).hasSize(3);
              assertSearchTermQuery(
                  t.must().get(0).queryOption(), "displayName", "Review order 42");
            });
  }

  @Test
  public void shouldQueryByProcessInstanceVariableValueFilter() {
    // given
    final VariableValueFilter.Builder variableValueFilterBuilder =
        new VariableValueFilter.Builder();
    variableValueFilterBuilder.name("test").valueOperation(UntypedOperation.of(eq("test"))).build();

    final VariableValueFilter variableFilterValue = variableValueFilterBuilder.build();

    final var filter =
        FilterBuilders.userTask((f) -> f.processInstanceVariables(List.of(variableFilterValue)));
    final var searchQuery = SearchQueryBuilders.userTaskSearchQuery((b) -> b.filter(filter));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            outerBoolQuery -> {
              assertThat(outerBoolQuery.must()).isNotEmpty();

              final SearchQuery outerMustQuery = outerBoolQuery.must().get(0);
              assertThat(outerMustQuery.queryOption()).isInstanceOf(SearchHasParentQuery.class);

              // Drill down into the nested SearchBoolQuery
              final SearchHasParentQuery nestedHasParentQuery =
                  (SearchHasParentQuery) outerMustQuery.queryOption();
              assertThat(nestedHasParentQuery.parentType())
                  .isEqualTo(TaskJoinRelationshipType.PROCESS.getType());

              // Drill down into the nested SearchHasChildQuery of the hasParentQuery
              final SearchHasChildQuery childQuery =
                  (SearchHasChildQuery) nestedHasParentQuery.query().queryOption();
              assertThat(childQuery.type())
                  .isEqualTo(TaskJoinRelationshipType.PROCESS_VARIABLE.getType());

              // Drill down into the nested SearchBoolQuery of the hasChildQuery
              final SearchBoolQuery innerBoolQuery =
                  (SearchBoolQuery) childQuery.query().queryOption();
              assertThat(innerBoolQuery.must()).hasSize(2);

              assertSearchTermQuery(innerBoolQuery.must().get(0).queryOption(), "name", "test");
              assertSearchTermQuery(innerBoolQuery.must().get(1).queryOption(), "value", "test");
            });
  }

  @Test
  public void shouldQueryByProcessInstanceVariableValueNotIn() {
    // Covers the same VariableValueFilterTransformer -> SearchQueryBuilders.variableOperation()
    // code path used by localVariables (identical wiring via getLocalVariablesQuery/
    // getProcessInstanceVariablesQuery, differing only in the join relationship type).
    // given
    final VariableValueFilter.Builder variableValueFilterBuilder =
        new VariableValueFilter.Builder();
    variableValueFilterBuilder
        .name("test")
        .valueOperation(UntypedOperation.of(Operation.notIn("excluded-1", "excluded-2")))
        .build();

    final VariableValueFilter variableFilterValue = variableValueFilterBuilder.build();

    final var filter =
        FilterBuilders.userTask((f) -> f.processInstanceVariables(List.of(variableFilterValue)));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            outerBoolQuery -> {
              final SearchHasParentQuery nestedHasParentQuery =
                  (SearchHasParentQuery) outerBoolQuery.must().get(0).queryOption();
              final SearchHasChildQuery childQuery =
                  (SearchHasChildQuery) nestedHasParentQuery.query().queryOption();
              assertThat(childQuery.type())
                  .isEqualTo(TaskJoinRelationshipType.PROCESS_VARIABLE.getType());

              final SearchBoolQuery innerBoolQuery =
                  (SearchBoolQuery) childQuery.query().queryOption();
              assertThat(innerBoolQuery.must()).hasSize(2);
              assertSearchTermQuery(innerBoolQuery.must().get(0).queryOption(), "name", "test");

              final SearchBoolQuery valueBoolQuery =
                  (SearchBoolQuery) innerBoolQuery.must().get(1).queryOption();
              assertThat(valueBoolQuery.mustNot()).hasSize(1);
              final SearchTermsQuery termsQuery =
                  (SearchTermsQuery) valueBoolQuery.mustNot().getFirst().queryOption();
              assertThat(termsQuery.field()).isEqualTo("value");
              assertThat(termsQuery.values())
                  .extracting(TypedValue::stringValue)
                  .containsExactlyInAnyOrder("excluded-1", "excluded-2");
            });
  }

  @Test
  public void shouldApplySingleAuthorizationCheck() {
    // given
    final var authorization =
        RequiredAuthorization.of(
            a -> a.processDefinition().readUserTask().resourceIds(List.of("1", "2")));
    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled());

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) -> {
              assertThat(boolQuery.must())
                  .anySatisfy(
                      query ->
                          assertSearchTermsQuery(
                              query.queryOption(), TaskTemplate.BPMN_PROCESS_ID, "1", "2"));
            });
  }

  @Test
  public void shouldApplyAnyOfAuthorizationCheck() {
    // given
    final var processDefinitionAuth =
        RequiredAuthorization.of(
            a -> a.processDefinition().readUserTask().resourceIds(List.of("pd-1", "pd-2")));
    final var userTaskAuth =
        RequiredAuthorization.of(
            a -> a.userTask().read().resourceIds(List.of("5", "55", "not-a-number")));
    final var authorizationCheck =
        AuthorizationCheck.enabled(
            AuthorizationConditions.anyOf(processDefinitionAuth, userTaskAuth));
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled());

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) ->
                assertThat(boolQuery.must())
                    .as("Top-level bool query must contain at least one authorization constraint")
                    .anySatisfy(
                        query ->
                            assertThat(query.queryOption())
                                .isInstanceOfSatisfying(
                                    SearchBoolQuery.class,
                                    t ->
                                        assertThat(t.should())
                                            .isNotEmpty()
                                            .satisfies(
                                                shouldList -> {
                                                  assertThat(shouldList)
                                                      .as(
                                                          "expected exactly two 'should' clauses: one for PROCESS_DEFINITION auth and one for USER_TASK auth")
                                                      .hasSize(2);

                                                  assertThat(shouldList.getFirst())
                                                      .satisfies(
                                                          shouldQuery ->
                                                              assertSearchTermsQuery(
                                                                  shouldQuery.queryOption(),
                                                                  TaskTemplate.BPMN_PROCESS_ID,
                                                                  "pd-1",
                                                                  "pd-2"));

                                                  assertThat(shouldList.get(1))
                                                      .satisfies(
                                                          shouldQuery ->
                                                              assertSearchTermsQuery(
                                                                  shouldQuery.queryOption(),
                                                                  TaskTemplate.KEY,
                                                                  5L,
                                                                  55L));
                                                }))));
  }

  @Test
  public void shouldReturnNonMatchWhenNoResourceIdsProvided() {
    // given
    final var authorization = RequiredAuthorization.of(a -> a.processDefinition().readUserTask());
    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled());

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final var queryVariant = searchQuery.queryOption();
    assertThat(queryVariant).isInstanceOf(SearchMatchNoneQuery.class);
  }

  @Test
  public void shouldApplyPropertyBasedAuthorizationForAssignee() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.user("john"));
    final var authorization =
        RequiredAuthorization.of(a -> a.userTask().read().authorizedByAssignee());
    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled(), authentication);

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) ->
                assertThat(boolQuery.must())
                    .anySatisfy(
                        query ->
                            assertSearchTermQuery(
                                query.queryOption(), TaskTemplate.ASSIGNEE, "john")));
  }

  @Test
  public void shouldApplyPropertyBasedAuthorizationForCandidateUsers() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.user("jane"));
    final var authorization =
        RequiredAuthorization.of(a -> a.userTask().read().authorizedByCandidateUsers());
    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled(), authentication);

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) ->
                assertThat(boolQuery.must())
                    .anySatisfy(
                        query ->
                            assertSearchTermQuery(
                                query.queryOption(), TaskTemplate.CANDIDATE_USERS, "jane")));
  }

  @Test
  public void shouldApplyPropertyBasedAuthorizationForCandidateGroups() {
    // given
    final var authentication =
        CamundaAuthentication.of(b -> b.user("alice").groupIds(List.of("group1", "group2")));
    final var authorization =
        RequiredAuthorization.of(a -> a.userTask().read().authorizedByCandidateGroups());
    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled(), authentication);

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) ->
                assertThat(boolQuery.must())
                    .anySatisfy(
                        query ->
                            assertSearchTermsQuery(
                                query.queryOption(),
                                TaskTemplate.CANDIDATE_GROUPS,
                                "group1",
                                "group2")));
  }

  @Test
  public void shouldApplyPropertyBasedAuthorizationForMultipleProperties() {
    // given
    final var authentication =
        CamundaAuthentication.of(b -> b.user("bob").groupIds(List.of("teamA")));
    final var authorization =
        RequiredAuthorization.of(
            a ->
                a.userTask()
                    .read()
                    .authorizedByAssignee()
                    .or()
                    .authorizedByCandidateUsers()
                    .or()
                    .authorizedByCandidateGroups());
    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled(), authentication);

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) ->
                assertThat(boolQuery.must())
                    .anySatisfy(
                        query ->
                            assertThat(query.queryOption())
                                .isInstanceOfSatisfying(
                                    SearchBoolQuery.class,
                                    innerBool -> {
                                      assertThat(innerBool.should()).hasSize(3);
                                      assertThat(innerBool.should())
                                          .anySatisfy(
                                              q ->
                                                  assertSearchTermQuery(
                                                      q.queryOption(),
                                                      TaskTemplate.ASSIGNEE,
                                                      "bob"));
                                      assertThat(innerBool.should())
                                          .anySatisfy(
                                              q ->
                                                  assertSearchTermQuery(
                                                      q.queryOption(),
                                                      TaskTemplate.CANDIDATE_USERS,
                                                      "bob"));
                                      assertThat(innerBool.should())
                                          .anySatisfy(
                                              q ->
                                                  assertSearchTermQuery(
                                                      q.queryOption(),
                                                      TaskTemplate.CANDIDATE_GROUPS,
                                                      "teamA"));
                                    })));
  }

  @Test
  public void shouldReturnMatchNoneWhenPropertyBasedAuthorizationWithNoAuthentication() {
    // given
    final var authorization =
        RequiredAuthorization.of(
            a ->
                a.userTask()
                    .read()
                    .resourcePropertyNames(java.util.Set.of(RequiredAuthorization.PROP_ASSIGNEE)));
    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled(), null);

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant).isInstanceOf(SearchMatchNoneQuery.class);
  }

  @Test
  public void shouldReturnMatchNoneForPropertyBasedAuthorizationWithWrongResourceType() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.user("user1"));
    final var authorization =
        RequiredAuthorization.of(a -> a.processDefinition().readUserTask().authorizedByAssignee());
    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled(), authentication);

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant).isInstanceOf(SearchMatchNoneQuery.class);
  }

  @Test
  public void shouldReturnMatchNoneForPropertyBasedAuthorizationWithUnknownProperty() {
    // given
    final var authentication = CamundaAuthentication.of(b -> b.user("user1"));
    final var authorization =
        RequiredAuthorization.of(a -> a.userTask().read().authorizedByProperty("unknownProperty"));
    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled(), authentication);

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant).isInstanceOf(SearchMatchNoneQuery.class);
  }

  @Test
  public void shouldIgnoreAuthorizationCheckWhenDisabled() {
    // given
    final var authorizationCheck = AuthorizationCheck.disabled();
    final var resourceAccessChecks =
        ResourceAccessChecks.of(authorizationCheck, TenantCheck.disabled());

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) -> {
              assertThat(boolQuery.must())
                  .anySatisfy(
                      query -> assertExistsQuery(query.queryOption(), "flowNodeInstanceId"));
            });

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(
                  t.must().get(1).queryOption(), "implementation", "ZEEBE_USER_TASK");
            });
  }

  @Test
  public void shouldApplyTenantCheck() {
    // given
    final var tenantCheck = TenantCheck.enabled(List.of("a", "b"));
    final var resourceAccessChecks =
        ResourceAccessChecks.of(AuthorizationCheck.disabled(), tenantCheck);

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) -> {
              assertThat(boolQuery.must())
                  .anySatisfy(
                      query ->
                          assertSearchTermsQuery(
                              query.queryOption(), TaskTemplate.TENANT_ID, "a", "b"));
            });
  }

  @Test
  public void shouldIgnoreTenantCheckWhenDisabled() {
    // given
    final var tenantCheck = TenantCheck.disabled();
    final var resourceAccessChecks =
        ResourceAccessChecks.of(AuthorizationCheck.disabled(), tenantCheck);

    // when
    final var searchQuery = transformQuery(FilterBuilders.userTask(b -> b), resourceAccessChecks);

    // then
    final SearchQueryOption queryVariant = searchQuery.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (boolQuery) -> {
              assertThat(boolQuery.must())
                  .anySatisfy(
                      query -> assertExistsQuery(query.queryOption(), "flowNodeInstanceId"));
            });

    assertThat(queryVariant)
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            (t) -> {
              assertSearchTermQuery(
                  t.must().get(1).queryOption(), "implementation", "ZEEBE_USER_TASK");
            });
  }

  @Test
  public void shouldApplyFilterAndChecks() {
    // given
    final var authorization =
        RequiredAuthorization.of(
            a -> a.processDefinition().readUserTask().resourceIds(List.of("1", "2")));

    final var authorizationCheck = AuthorizationCheck.enabled(authorization);
    final var tenantCheck = TenantCheck.enabled(List.of("a", "b"));
    final var resourceAccessChecks = ResourceAccessChecks.of(authorizationCheck, tenantCheck);

    // when
    final var searchQuery =
        transformQuery(FilterBuilders.userTask(b -> b.names("abc")), resourceAccessChecks);

    // then
    final var queryVariant = searchQuery.queryOption();
    assertThat(queryVariant)
        .isInstanceOfSatisfying(SearchBoolQuery.class, t -> assertThat(t.must()).hasSize(3));
  }

  @Test
  public void shouldQueryWithOrConditions() {
    // given - assignee plus an $or over candidateGroup and candidateUser
    final var filter =
        FilterBuilders.userTask(
            f ->
                f.assignees("user1")
                    .addOrOperation(new Builder().candidateGroups("groupA").build())
                    .addOrOperation(new Builder().candidateUsers("user2").build()));

    // when
    final var searchRequest = transformQuery(filter);

    // then
    final var queryVariant = searchRequest.queryOption();
    assertThat(queryVariant).isInstanceOf(SearchBoolQuery.class);
    final SearchBoolQuery outerBool = (SearchBoolQuery) queryVariant;

    // assignee, the two clauses that always scope the query to Zeebe user tasks, and the OR clause
    assertThat(outerBool.must()).hasSize(4);
    assertSearchTermQuery(outerBool.must().get(0).queryOption(), "assignee", "user1");

    assertThat(outerBool.must().get(3).queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            orBool -> {
              assertThat(orBool.should()).hasSize(2);
              assertSearchTermQuery(
                  orBool.should().get(0).queryOption(), "candidateGroups", "groupA");
              assertSearchTermQuery(
                  orBool.should().get(1).queryOption(), "candidateUsers", "user2");
            });
  }

  @Test
  public void shouldNotAddOrClauseWhenOrFiltersIsNull() {
    // given
    final var filter = FilterBuilders.userTask(f -> f.assignees("user1"));

    // then
    assertThat(filter.orFilters()).isNull();
  }

  @Test
  public void shouldNotAddOrClauseWhenOrFiltersIsEmpty() {
    // given
    final var filter = FilterBuilders.userTask(f -> f.assignees("user1").orFilters(List.of()));

    // when
    final var searchRequest = transformQuery(filter);

    // then - assignee plus the two always-on clauses, with no OR wrapper appended
    assertThat(searchRequest.queryOption())
        .isInstanceOfSatisfying(
            SearchBoolQuery.class,
            t -> {
              assertThat(t.must()).hasSize(3);
              assertSearchTermQuery(t.must().get(0).queryOption(), "assignee", "user1");
            });
  }

  private static void assertSearchTermQuery(
      final SearchQueryOption query, final String field, final Object expectedValue) {
    assertThat(query)
        .isInstanceOfSatisfying(
            SearchTermQuery.class,
            term -> {
              assertThat(term.field()).isEqualTo(field);
              assertThat(term.value().value()).isEqualTo(expectedValue);
            });
  }

  private static void assertSearchTermsQuery(
      final SearchQueryOption query, final String field, final String... expected) {
    assertThat(query)
        .isInstanceOfSatisfying(
            SearchTermsQuery.class,
            terms -> {
              assertThat(terms.field()).isEqualTo(field);
              assertThat(terms.values()).extracting(TypedValue::value).containsExactly(expected);
            });
  }

  private static void assertSearchTermsQuery(
      final SearchQueryOption query, final String field, final Long... expected) {
    assertThat(query)
        .isInstanceOfSatisfying(
            SearchTermsQuery.class,
            terms -> {
              assertThat(terms.field()).isEqualTo(field);
              assertThat(terms.values()).extracting(TypedValue::value).containsExactly(expected);
            });
  }

  private static void assertExistsQuery(final SearchQueryOption query, final String field) {
    assertThat(query)
        .isInstanceOfSatisfying(
            SearchExistsQuery.class, exists -> assertThat(exists.field()).isEqualTo(field));
  }
}
