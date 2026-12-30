/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.gateway.mcp.tool.element.instance;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static io.camunda.gateway.mcp.tool.CallToolResultAssertions.assertTextContentFallback;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.gateway.mcp.OperationalToolsTest;
import io.camunda.gateway.protocol.model.ElementInstanceSearchQueryResult;
import io.camunda.gateway.protocol.model.ElementInstanceWaitStateQueryResult;
import io.camunda.gateway.protocol.model.MessageWaitStateDetails;
import io.camunda.gateway.protocol.model.VariableSearchQueryResult;
import io.camunda.search.entities.FlowNodeInstanceEntity;
import io.camunda.search.entities.FlowNodeInstanceEntity.FlowNodeState;
import io.camunda.search.entities.FlowNodeInstanceEntity.FlowNodeType;
import io.camunda.search.entities.VariableEntity;
import io.camunda.search.entities.WaitStateEntity;
import io.camunda.search.entities.WaitStateMessageDetails;
import io.camunda.search.filter.Operation;
import io.camunda.search.query.ElementInstanceWaitStateQuery;
import io.camunda.search.query.FlowNodeInstanceQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.query.VariableQuery;
import io.camunda.search.sort.SortOption.FieldSorting;
import io.camunda.search.sort.SortOrder;
import io.camunda.service.ElementInstanceServices;
import io.camunda.service.exception.ServiceException;
import io.camunda.service.exception.ServiceException.Status;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

@ExtendWith(MockitoExtension.class)
@ContextConfiguration(classes = {ElementInstanceTools.class})
@TestPropertySource(properties = "camunda.physical-tenants.tenantb.data.wait-states.enabled=false")
class ElementInstanceToolsTest extends OperationalToolsTest {

  @MockitoBean private ElementInstanceServices elementInstanceServices;
  @MockitoBean private PhysicalTenantIds physicalTenantIds;
  @Autowired private JsonMapper objectMapper;
  @Captor private ArgumentCaptor<ElementInstanceWaitStateQuery> waitQueryCaptor;
  @Captor private ArgumentCaptor<FlowNodeInstanceQuery> elementQueryCaptor;

  @BeforeEach
  void wireServiceRegistry() {
    when(serviceRegistry.elementInstanceServices(DEFAULT_PHYSICAL_TENANT_ID))
        .thenReturn(elementInstanceServices);
  }

  @ParameterizedTest
  @ValueSource(strings = {"searchElementInstances", "searchElementInstanceWaitStates"})
  void shouldRejectInvalidProcessInstanceKey(final String tool) {
    // when
    final var result =
        mcpClient.callTool(
            CallToolRequest.builder(tool)
                .arguments(Map.of("filter", Map.of("processInstanceKey", "invalid")))
                .build());

    // then
    assertThat(assertProblem(result, HttpStatus.BAD_REQUEST).getDetail())
        .contains("processInstanceKey");
    verifyNoInteractions(elementInstanceServices);
  }

  @ParameterizedTest
  @ValueSource(strings = {"searchElementInstances", "searchElementInstanceWaitStates"})
  void shouldRejectPageLimitAboveMaximum(final String tool) {
    // when
    final var result =
        mcpClient.callTool(
            CallToolRequest.builder(tool)
                .arguments(Map.of("page", Map.of("limit", 10001)))
                .build());

    // then
    assertThat(result.isError()).isTrue();
    assertThat(result.content())
        .singleElement()
        .isInstanceOfSatisfying(
            TextContent.class, text -> assertThat(text.text()).contains("page.limit"));
    verifyNoInteractions(elementInstanceServices);
  }

  @ParameterizedTest
  @ValueSource(strings = {"searchElementInstances", "searchElementInstanceWaitStates"})
  void shouldMapPermissionErrorsForTheRequestedPhysicalTenant(final String tool) {
    // given
    when(physicalTenantIds.known()).thenReturn(Set.of("tenanta"));
    when(serviceRegistry.elementInstanceServices("tenanta")).thenReturn(elementInstanceServices);
    final var forbidden = new ServiceException("Permission denied", Status.FORBIDDEN);
    when(elementInstanceServices.search(
            any(FlowNodeInstanceQuery.class), eq(AUTHENTICATION_WITH_DEFAULT_TENANT)))
        .thenThrow(forbidden);
    when(elementInstanceServices.searchWaitStates(any(), eq(AUTHENTICATION_WITH_DEFAULT_TENANT)))
        .thenThrow(forbidden);

    // when
    try (final var client = createMcpClient("/physical-tenants/tenanta/mcp/cluster")) {
      final var result = client.callTool(CallToolRequest.builder(tool).arguments(Map.of()).build());

      // then
      verify(serviceRegistry).elementInstanceServices("tenanta");
      assertThat(assertProblem(result, HttpStatus.FORBIDDEN).getDetail())
          .isEqualTo("Permission denied");
    }
  }

  private ProblemDetail assertProblem(final CallToolResult result, final HttpStatus status) {
    assertThat(result.isError()).isTrue();
    assertTextContentFallback(result);
    final var problem = objectMapper.convertValue(result.structuredContent(), ProblemDetail.class);
    assertThat(problem.getStatus()).isEqualTo(status.value());
    return problem;
  }

  @Nested
  class SearchElementInstanceWaitStates {
    @Test
    void shouldSearchOldestWaitsWithDetailsAndPreserveUnknownStartDates() {
      // given
      final var wait =
          new WaitStateEntity.Builder()
              .processInstanceKey(101L)
              .rootProcessInstanceKey(100L)
              .elementId("receivePayment")
              .elementType(FlowNodeType.RECEIVE_TASK)
              .bpmnProcessId("order")
              .tenantId("<default>")
              .details(new WaitStateMessageDetails("payment", "order-1"));
      final var known =
          wait.waitStateKey(201L)
              .elementInstanceKey(301L)
              .startDate(OffsetDateTime.parse("2026-01-02T10:00:00Z"))
              .build();
      final var legacy = wait.waitStateKey(202L).elementInstanceKey(302L).startDate(null).build();
      when(elementInstanceServices.searchWaitStates(any(), any()))
          .thenReturn(new SearchQueryResult<>(2, false, List.of(known, legacy), "first", "last"));

      // when
      final var result =
          mcpClient.callTool(
              CallToolRequest.builder("searchElementInstanceWaitStates")
                  .arguments(
                      Map.of(
                          "filter",
                              Map.of(
                                  "processInstanceKey",
                                  "101",
                                  "elementId",
                                  "receivePayment",
                                  "elementType",
                                  "RECEIVE_TASK",
                                  "waitStateType",
                                  "MESSAGE"),
                          "sort", List.of(Map.of("field", "startDate", "order", "ASC")),
                          "page", Map.of("limit", 3)))
                  .build());

      // then
      assertThat(result.isError()).isFalse();
      final var response =
          objectMapper.convertValue(
              result.structuredContent(), ElementInstanceWaitStateQueryResult.class);
      assertThat(response.getPage().getTotalItems()).isEqualTo(2);
      assertThat(response.getPage().getHasMoreTotalItems()).isFalse();
      assertThat(response.getPage().getStartCursor()).isEqualTo("first");
      assertThat(response.getPage().getEndCursor()).isEqualTo("last");
      assertThat(response.getItems()).hasSize(2);
      final var item = response.getItems().getFirst();
      assertThat(item.getStartDate()).isEqualTo("2026-01-02T10:00:00.000Z");
      assertThat(item.getElementInstanceKey()).isEqualTo("301");
      assertThat(item.getProcessInstanceKey()).isEqualTo("101");
      assertThat(item.getRootProcessInstanceKey()).isEqualTo("100");
      assertThat(item.getBpmnProcessId()).isEqualTo("order");
      assertThat(item.getElementId()).isEqualTo("receivePayment");
      assertThat(item.getElementType().getValue()).isEqualTo("RECEIVE_TASK");
      assertThat(item.getTenantId()).isEqualTo("<default>");
      assertThat(item.getDetails())
          .isInstanceOfSatisfying(
              MessageWaitStateDetails.class,
              details -> {
                assertThat(details.getWaitStateType()).isEqualTo("MESSAGE");
                assertThat(details.getMessageName()).isEqualTo("payment");
                assertThat(details.getCorrelationKey()).isEqualTo("order-1");
              });
      assertThat(response.getItems().getLast().getStartDate()).isNull();
      assertTextContentFallback(result);

      verify(elementInstanceServices)
          .searchWaitStates(
              waitQueryCaptor.capture(),
              eq(OperationalToolsTest.AUTHENTICATION_WITH_DEFAULT_TENANT));
      final var query = waitQueryCaptor.getValue();
      assertThat(query.filter().processInstanceKeyOperations()).containsExactly(Operation.eq(101L));
      assertThat(query.filter().elementIdOperations())
          .containsExactly(Operation.eq("receivePayment"));
      assertThat(query.filter().elementTypeOperations())
          .containsExactly(Operation.eq("RECEIVE_TASK"));
      assertThat(query.filter().waitStateTypeOperations()).containsExactly(Operation.eq("MESSAGE"));
      assertThat(query.sort().orderings())
          .containsExactly(new FieldSorting("startDate", SortOrder.ASC));
      assertThat(query.page().size()).isEqualTo(3);
    }

    @Test
    void shouldReturnEmptyPageWhenNoWaitsMatch() {
      // given
      when(elementInstanceServices.searchWaitStates(
              any(), eq(OperationalToolsTest.AUTHENTICATION_WITH_DEFAULT_TENANT)))
          .thenReturn(SearchQueryResult.empty());

      // when
      final var result =
          mcpClient.callTool(
              CallToolRequest.builder("searchElementInstanceWaitStates")
                  .arguments(Map.of())
                  .build());

      // then
      assertThat(result.isError()).isFalse();
      final var response =
          objectMapper.convertValue(
              result.structuredContent(), ElementInstanceWaitStateQueryResult.class);
      assertThat(response.getItems()).isEmpty();
      assertThat(response.getPage().getTotalItems()).isZero();
    }

    @Test
    void shouldRespectDisabledTrackingForTheRequestedPhysicalTenant() {
      // given
      when(physicalTenantIds.known()).thenReturn(Set.of("tenantb"));
      when(serviceRegistry.elementInstanceServices("tenantb")).thenReturn(elementInstanceServices);
      when(elementInstanceServices.searchWaitStates(any(), any()))
          .thenReturn(SearchQueryResult.empty());

      // when
      try (final var client = createMcpClient("/physical-tenants/tenantb/mcp/cluster")) {
        final var result =
            client.callTool(
                CallToolRequest.builder("searchElementInstanceWaitStates")
                    .arguments(Map.of())
                    .build());

        // then
        assertThat(assertProblem(result, HttpStatus.CONFLICT).getDetail())
            .contains("Wait-state tracking is disabled");
        verifyNoInteractions(elementInstanceServices);
      }
    }

    @Nested
    @TestPropertySource(properties = "camunda.data.wait-states.enabled=false")
    class TrackingDisabled {
      @Test
      void shouldExplainDisabledTrackingWithoutSearching() {
        // when
        final var result =
            mcpClient.callTool(
                CallToolRequest.builder("searchElementInstanceWaitStates")
                    .arguments(Map.of())
                    .build());

        // then
        assertThat(assertProblem(result, HttpStatus.CONFLICT).getDetail())
            .contains("Wait-state tracking is disabled", "camunda.data.wait-states.enabled");
        verifyNoInteractions(elementInstanceServices);
      }
    }
  }

  @Nested
  class SearchElementInstances {
    @Test
    void shouldSearchCompletedElementsByDateRangeWithSortAndPaging() {
      // given
      final var start = OffsetDateTime.parse("2026-02-01T09:00:00Z");
      final var end = OffsetDateTime.parse("2026-02-02T10:00:00Z");
      final var element =
          new FlowNodeInstanceEntity(
              401L,
              402L,
              403L,
              404L,
              start,
              end,
              "review",
              "Review",
              null,
              FlowNodeType.USER_TASK,
              FlowNodeState.COMPLETED,
              false,
              null,
              "invoice",
              "<default>",
              1);
      when(elementInstanceServices.search(any(FlowNodeInstanceQuery.class), any()))
          .thenReturn(new SearchQueryResult<>(1, false, List.of(element), "first", "last"));

      // when
      final var result =
          mcpClient.callTool(
              CallToolRequest.builder("searchElementInstances")
                  .arguments(
                      Map.of(
                          "filter",
                              Map.of(
                                  "processInstanceKey",
                                  "402",
                                  "elementId",
                                  "review",
                                  "type",
                                  "USER_TASK",
                                  "state",
                                  "COMPLETED",
                                  "startDate",
                                  Map.of("from", "2026-02-01T09:00:00Z"),
                                  "endDate",
                                  Map.of("to", "2026-02-03T00:00:00Z")),
                          "sort", List.of(Map.of("field", "startDate", "order", "DESC")),
                          "page", Map.of("limit", 5, "after", "WzEwMjRd")))
                  .build());

      // then
      assertThat(result.isError()).isFalse();
      final var response =
          objectMapper.convertValue(
              result.structuredContent(), ElementInstanceSearchQueryResult.class);
      assertThat(response.getPage().getTotalItems()).isEqualTo(1);
      assertThat(response.getPage().getHasMoreTotalItems()).isFalse();
      assertThat(response.getPage().getStartCursor()).isEqualTo("first");
      assertThat(response.getPage().getEndCursor()).isEqualTo("last");
      assertThat(response.getItems())
          .singleElement()
          .satisfies(
              item -> {
                assertThat(item.getElementInstanceKey()).isEqualTo("401");
                assertThat(item.getProcessInstanceKey()).isEqualTo("402");
                assertThat(item.getRootProcessInstanceKey()).isEqualTo("403");
                assertThat(item.getProcessDefinitionKey()).isEqualTo("404");
                assertThat(item.getProcessDefinitionId()).isEqualTo("invoice");
                assertThat(item.getElementId()).isEqualTo("review");
                assertThat(item.getElementName()).isEqualTo("Review");
                assertThat(item.getType().getValue()).isEqualTo("USER_TASK");
                assertThat(item.getState().getValue()).isEqualTo("COMPLETED");
                assertThat(item.getStartDate()).isEqualTo("2026-02-01T09:00:00.000Z");
                assertThat(item.getEndDate()).isEqualTo("2026-02-02T10:00:00.000Z");
                assertThat(item.getHasIncident()).isFalse();
                assertThat(item.getIncidentKey()).isNull();
                assertThat(item.getTenantId()).isEqualTo("<default>");
              });
      assertTextContentFallback(result);

      verify(elementInstanceServices)
          .search(
              elementQueryCaptor.capture(),
              eq(OperationalToolsTest.AUTHENTICATION_WITH_DEFAULT_TENANT));
      final var query = elementQueryCaptor.getValue();
      assertThat(query.filter().processInstanceKeys()).containsExactly(402L);
      assertThat(query.filter().flowNodeIdOperations()).containsExactly(Operation.eq("review"));
      assertThat(query.filter().types()).containsExactly(FlowNodeType.USER_TASK);
      assertThat(query.filter().stateOperations()).containsExactly(Operation.eq("COMPLETED"));
      assertThat(query.filter().startDateOperations()).containsExactly(Operation.gte(start));
      assertThat(query.filter().endDateOperations())
          .containsExactly(Operation.lt(OffsetDateTime.parse("2026-02-03T00:00:00Z")));
      assertThat(query.sort().orderings())
          .containsExactly(new FieldSorting("startDate", SortOrder.DESC));
      assertThat(query.page().size()).isEqualTo(5);
      assertThat(query.page().after()).isEqualTo("WzEwMjRd");
    }
  }

  @Nested
  class SearchElementInstanceVariables {

    private static final VariableEntity VARIABLE =
        new VariableEntity(
            10L, "city", "\\\"Ber", "\\\"Berlin\\\"", true, 3L, 1L, 1L, "process", "tenant");

    @Captor private ArgumentCaptor<VariableQuery> variableQueryCaptor;

    @Test
    void shouldSearchTheEffectiveVariablesWithFilterSortAndPaging() {
      // given
      when(elementInstanceServices.searchEffectiveVariables(anyLong(), any(), any()))
          .thenReturn(SearchQueryResult.of(VARIABLE));

      // when
      final var result =
          mcpClient.callTool(
              CallToolRequest.builder("searchElementInstanceVariables")
                  .arguments(
                      Map.of(
                          "elementInstanceKey",
                          3L,
                          "filter",
                          Map.of("name", "city"),
                          "sort",
                          List.of(Map.of("field", "name", "order", "ASC")),
                          "page",
                          Map.of("limit", 10, "from", 5)))
                  .build());

      // then
      assertThat(result.isError()).isFalse();
      assertTextContentFallback(result);
      final var searchResult =
          objectMapper.convertValue(result.structuredContent(), VariableSearchQueryResult.class);
      assertThat(searchResult.getItems())
          .singleElement()
          .satisfies(
              variable -> {
                assertThat(variable.getName()).isEqualTo("city");
                assertThat(variable.getScopeKey()).isEqualTo("3");
                assertThat(variable.getIsTruncated()).isTrue();
              });

      verify(elementInstanceServices)
          .searchEffectiveVariables(eq(3L), variableQueryCaptor.capture(), any());
      final var query = variableQueryCaptor.getValue();
      assertThat(query.filter().nameOperations()).containsExactly(Operation.eq("city"));
      assertThat(query.sort().orderings())
          .extracting(FieldSorting::field, FieldSorting::order)
          .containsExactly(tuple("name", SortOrder.ASC));
      assertThat(query.page().size()).isEqualTo(10);
      assertThat(query.page().from()).isEqualTo(5);
    }

    @Test
    void shouldReturnFullValuesWhenNotTruncated() {
      // given
      when(elementInstanceServices.searchEffectiveVariables(anyLong(), any(), any()))
          .thenReturn(SearchQueryResult.of(VARIABLE));

      // when
      final var result =
          mcpClient.callTool(
              CallToolRequest.builder("searchElementInstanceVariables")
                  .arguments(Map.of("elementInstanceKey", 3L, "truncateValues", false))
                  .build());

      // then
      assertThat(result.isError()).isFalse();
      final var searchResult =
          objectMapper.convertValue(result.structuredContent(), VariableSearchQueryResult.class);
      assertThat(searchResult.getItems())
          .singleElement()
          .satisfies(
              variable -> {
                assertThat(variable.getIsTruncated()).isFalse();
                assertThat(variable.getValue()).isEqualTo(VARIABLE.fullValue());
              });
    }

    @Test
    void shouldSearchWithTheServicesOfTheRequestedPhysicalTenant() {
      // given
      final var tenantAServices = mock(ElementInstanceServices.class);
      when(physicalTenantIds.known()).thenReturn(Set.of("tenanta"));
      when(serviceRegistry.elementInstanceServices("tenanta")).thenReturn(tenantAServices);
      when(tenantAServices.searchEffectiveVariables(eq(3L), any(), any()))
          .thenReturn(SearchQueryResult.of(VARIABLE));

      // when
      try (final var client = createMcpClient("/physical-tenants/tenanta/mcp/cluster")) {
        final var result =
            client.callTool(
                CallToolRequest.builder("searchElementInstanceVariables")
                    .arguments(Map.of("elementInstanceKey", 3L))
                    .build());

        // then
        assertThat(result.isError()).isFalse();
        verify(tenantAServices).searchEffectiveVariables(eq(3L), any(), any());
        verifyNoInteractions(elementInstanceServices);
      }
    }

    @Test
    void shouldRejectANonPositiveElementInstanceKey() {
      // when
      final var result =
          mcpClient.callTool(
              CallToolRequest.builder("searchElementInstanceVariables")
                  .arguments(Map.of("elementInstanceKey", -3L))
                  .build());

      // then
      assertThat(result.isError()).isTrue();
      assertThat(result.content())
          .singleElement()
          .isInstanceOfSatisfying(
              TextContent.class,
              text ->
                  assertThat(text.text())
                      .isEqualTo(
                          "elementInstanceKey: Element instance key must be a positive number."));
      verifyNoInteractions(elementInstanceServices);
    }
  }
}
