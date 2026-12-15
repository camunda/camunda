/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.gateway.mapping.http.search.SearchQueryFilterMapper;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.CaseEntity.CaseStageEntity;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import io.camunda.search.entities.CaseEntity.CaseState;
import io.camunda.search.filter.CaseStageFilter;
import io.camunda.search.filter.Operation;
import io.camunda.search.query.CaseQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.sort.CaseSort;
import io.camunda.security.api.context.CamundaAuthenticationProvider;
import io.camunda.service.CaseServices;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.registry.ServiceRegistry;
import io.camunda.zeebe.gateway.rest.RestControllerTest;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.json.JsonCompareMode;

@WebMvcTest(CaseController.class)
class CaseQueryControllerTest extends RestControllerTest {

  static final String CASES_SEARCH_URL = "/v2/cases/search";

  private static final long CASE_KEY = 2251799813685251L;
  private static final long PROCESS_INSTANCE_KEY = 2251799813685249L;

  private static final CaseEntity CASE_ENTITY =
      new CaseEntity(
          CASE_KEY,
          PROCESS_INSTANCE_KEY,
          "loan-case",
          "<default>",
          "B-1",
          "Loan for Alice",
          CaseState.ACTIVE,
          List.of(
              new CaseStageEntity(
                  CASE_KEY,
                  "stage-a",
                  "Stage A",
                  true,
                  false,
                  CaseStageState.ACTIVE,
                  List.of("stage-b"))));

  @MockitoBean private CaseServices caseServices;
  @MockitoBean private CamundaAuthenticationProvider authenticationProvider;
  @MockitoBean private ServiceRegistry serviceRegistry;

  @BeforeEach
  void setUp() {
    when(serviceRegistry.caseServices(any())).thenReturn(caseServices);
    when(authenticationProvider.getCamundaAuthentication())
        .thenReturn(AUTHENTICATION_WITH_DEFAULT_TENANT);
    when(caseServices.search(any(CaseQuery.class), any())).thenReturn(resultOf(CASE_ENTITY));
  }

  @Test
  void shouldReturnOneCaseWithoutSearchWrapper() {
    // given
    when(caseServices.getByKey(CASE_KEY, AUTHENTICATION_WITH_DEFAULT_TENANT))
        .thenReturn(CASE_ENTITY);

    // when / then
    webClient
        .get()
        .uri("/v2/cases/{caseKey}", CASE_KEY)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .jsonPath("$.caseKey")
        .isEqualTo(String.valueOf(CASE_KEY))
        .jsonPath("$.stages[0].start")
        .isEqualTo(true)
        .jsonPath("$.stages[0].nextStageIds[0]")
        .isEqualTo("stage-b")
        .jsonPath("$.items")
        .doesNotExist()
        .jsonPath("$.page")
        .doesNotExist();
  }

  @Test
  void shouldReturnNotFoundForUnknownCaseKey() {
    // given
    when(caseServices.getByKey(CASE_KEY, AUTHENTICATION_WITH_DEFAULT_TENANT))
        .thenThrow(new ServiceException("Case not found", ServiceException.Status.NOT_FOUND));

    // when / then
    webClient
        .get()
        .uri("/v2/cases/{caseKey}", CASE_KEY)
        .exchange()
        .expectStatus()
        .isNotFound()
        .expectHeader()
        .contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .jsonPath("$.detail")
        .isEqualTo("Case not found")
        .jsonPath("$.status")
        .isEqualTo(404);
  }

  @Test
  void shouldSearchCasesWithEmptyBody() {
    // given
    final var expected =
        """
        {
          "items": [
            {
              "caseKey": "%d",
              "processInstanceKey": "%d",
              "processDefinitionId": "loan-case",
              "tenantId": "<default>",
              "businessId": "B-1",
              "title": "Loan for Alice",
              "state": "ACTIVE",
              "stages": [
                {
                  "elementId": "stage-a",
                  "name": "Stage A",
                  "start": true,
                  "alternative": false,
                  "state": "ACTIVE",
                  "nextStageIds": ["stage-b"]
                }
              ]
            }
          ],
          "page": {
            "totalItems": 1,
            "startCursor": "f",
            "endCursor": "v",
            "hasMoreTotalItems": false
          }
        }
        """
            .formatted(CASE_KEY, PROCESS_INSTANCE_KEY);

    // when / then
    webClient
        .post()
        .uri(CASES_SEARCH_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isOk()
        .expectHeader()
        .contentType(MediaType.APPLICATION_JSON)
        .expectBody()
        .json(expected, JsonCompareMode.STRICT);

    assertThat(captureQuery()).isEqualTo(new CaseQuery.Builder().build());
  }

  @Test
  void shouldReturnNullBusinessIdAndTitle() {
    // given
    when(caseServices.search(any(CaseQuery.class), any()))
        .thenReturn(
            resultOf(
                new CaseEntity(
                    CASE_KEY,
                    PROCESS_INSTANCE_KEY,
                    "loan-case",
                    "<default>",
                    null,
                    null,
                    CaseState.ACTIVE,
                    List.of())));

    // when / then
    webClient
        .post()
        .uri(CASES_SEARCH_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .exchange()
        .expectStatus()
        .isOk()
        .expectBody()
        .jsonPath("$.items[0].businessId")
        .value(v -> assertThat(v).isNull())
        .jsonPath("$.items[0].title")
        .value(v -> assertThat(v).isNull())
        .consumeWith(
            r -> {
              final var body = new String(r.getResponseBody());
              assertThat(body).contains("\"businessId\":null", "\"title\":null");
            });
  }

  @Test
  void shouldMapAllFilters() {
    // when
    search(
        """
        {
          "filter": {
            "caseKey": "1",
            "processInstanceKey": { "$in": ["2"] },
            "processDefinitionId": { "$like": "loan*" },
            "tenantId": "t",
            "businessId": "B-1",
            "title": { "$like": "Loan for*" },
            "state": "ACTIVE"
          }
        }
        """);

    // then
    final var filter = captureQuery().filter();
    assertThat(filter.caseKeyOperations()).containsExactly(Operation.eq(1L));
    assertThat(filter.processInstanceKeyOperations()).containsExactly(Operation.in(2L));
    assertThat(filter.processDefinitionIdOperations()).containsExactly(Operation.like("loan*"));
    assertThat(filter.tenantIdOperations()).containsExactly(Operation.eq("t"));
    assertThat(filter.businessIdOperations()).containsExactly(Operation.eq("B-1"));
    assertThat(filter.titleOperations()).containsExactly(Operation.like("Loan for*"));
    assertThat(filter.stateOperations()).containsExactly(Operation.eq("ACTIVE"));
  }

  @Test
  void shouldMapStageFilters() {
    // when
    search(
        """
        {
          "filter": {
            "stages": [
              { "elementId": "a", "state": { "$in": ["ACTIVE", "COMPLETED"] } },
              { "elementId": "b" }
            ]
          }
        }
        """);

    // then
    final List<CaseStageFilter> stages = captureQuery().filter().stageFilters();
    assertThat(stages).hasSize(2);
    assertThat(stages.get(0).elementIdOperations()).containsExactly(Operation.eq("a"));
    assertThat(stages.get(0).stateOperations())
        .containsExactly(Operation.in("ACTIVE", "COMPLETED"));
    assertThat(stages.get(1).elementIdOperations()).containsExactly(Operation.eq("b"));
    assertThat(stages.get(1).stateOperations()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({
    "caseKey,ASC",
    "caseKey,DESC",
    "processInstanceKey,ASC",
    "processInstanceKey,DESC",
    "processDefinitionId,ASC",
    "processDefinitionId,DESC",
    "tenantId,ASC",
    "tenantId,DESC",
    "businessId,ASC",
    "businessId,DESC",
    "title,ASC",
    "title,DESC",
    "state,ASC",
    "state,DESC"
  })
  void shouldSortByField(final String field, final String order) {
    // when
    search(
        """
        { "sort": [{ "field": "%s", "order": "%s" }] }
        """
            .formatted(field, order));

    // then
    final var expected =
        CaseSort.of(
            s -> {
              final var b =
                  switch (field) {
                    case "caseKey" -> s.caseKey();
                    case "processInstanceKey" -> s.processInstanceKey();
                    case "processDefinitionId" -> s.processDefinitionId();
                    case "tenantId" -> s.tenantId();
                    case "businessId" -> s.businessId();
                    case "title" -> s.title();
                    default -> s.state();
                  };
              return "ASC".equals(order) ? b.asc() : b.desc();
            });
    assertThat(captureQuery().sort()).isEqualTo(expected);
  }

  @Test
  void shouldRejectUnknownSortField() {
    expectBadRequest(
        """
        { "sort": [{ "field": "stages" }] }
        """);
  }

  @Test
  void shouldRejectInvalidCaseKey() {
    expectBadRequest(
        """
        { "filter": { "caseKey": "abc" } }
        """);
    expectBadRequest(
        """
        { "filter": { "caseKey": { "$in": ["abc"] } } }
        """);
  }

  @Test
  void shouldRejectLikeOnEnumFilters() {
    expectBadRequest(
        """
        { "filter": { "state": { "$like": "ACTIV*" } } }
        """);
    expectBadRequest(
        """
        { "filter": { "stages": [{ "state": { "$like": "ACTIV*" } }] } }
        """);
  }

  @Test
  void shouldRejectMoreThanMaxStageFilters() {
    final int count = SearchQueryFilterMapper.MAX_CASE_STAGE_FILTERS + 1;

    webClient
        .post()
        .uri(CASES_SEARCH_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(stagesBody(count))
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .jsonPath("$.detail")
        .value(
            detail ->
                assertThat((String) detail)
                    .contains(
                        "filter.stages",
                        "%d entries".formatted(count),
                        "at most %d entries"
                            .formatted(SearchQueryFilterMapper.MAX_CASE_STAGE_FILTERS)));

    verify(caseServices, never()).search(any(CaseQuery.class), any());
  }

  @Test
  void shouldAcceptMaxStageFilters() {
    search(stagesBody(SearchQueryFilterMapper.MAX_CASE_STAGE_FILTERS));

    assertThat(captureQuery().filter().stageFilters())
        .hasSize(SearchQueryFilterMapper.MAX_CASE_STAGE_FILTERS);
  }

  @Test
  void shouldRejectNullStageFilterEntry() {
    expectBadRequest(
        """
        { "filter": { "stages": [null] } }
        """);
  }

  @Test
  void shouldRejectUnknownState() {
    expectBadRequest(
        """
        { "filter": { "state": "FOO" } }
        """);
  }

  private void search(final String body) {
    webClient
        .post()
        .uri(CASES_SEARCH_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(body)
        .exchange()
        .expectStatus()
        .isOk();
  }

  private void expectBadRequest(final String body) {
    webClient
        .post()
        .uri(CASES_SEARCH_URL)
        .accept(MediaType.APPLICATION_JSON)
        .contentType(MediaType.APPLICATION_JSON)
        .bodyValue(body)
        .exchange()
        .expectStatus()
        .isBadRequest()
        .expectHeader()
        .contentType(MediaType.APPLICATION_PROBLEM_JSON)
        .expectBody()
        .jsonPath("$.status")
        .isEqualTo(400);

    verify(caseServices, never()).search(any(CaseQuery.class), any());
  }

  private static String stagesBody(final int count) {
    return IntStream.range(0, count)
        .mapToObj(i -> "{\"elementId\":\"stage%d\"}".formatted(i))
        .collect(Collectors.joining(",", "{\"filter\":{\"stages\":[", "]}}"));
  }

  private CaseQuery captureQuery() {
    final var captor = ArgumentCaptor.forClass(CaseQuery.class);
    verify(caseServices).search(captor.capture(), any());
    return captor.getValue();
  }

  private static SearchQueryResult<CaseEntity> resultOf(final CaseEntity entity) {
    return new SearchQueryResult.Builder<CaseEntity>()
        .total(1)
        .startCursor("f")
        .endCursor("v")
        .items(List.of(entity))
        .build();
  }
}
