/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.client.cases;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.assertj.core.groups.Tuple.tuple;

import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.filter.CaseStageFilter;
import io.camunda.client.api.search.response.Case;
import io.camunda.client.api.search.response.CaseStage;
import io.camunda.client.api.search.response.SearchResponse;
import io.camunda.client.protocol.rest.CaseResult;
import io.camunda.client.protocol.rest.CaseSearchQuery;
import io.camunda.client.protocol.rest.CaseSearchQueryResult;
import io.camunda.client.protocol.rest.CaseSearchQuerySortRequest;
import io.camunda.client.protocol.rest.CaseStageResult;
import io.camunda.client.protocol.rest.CaseStageStateEnum;
import io.camunda.client.protocol.rest.CaseStateEnum;
import io.camunda.client.protocol.rest.SearchQueryPageRequest;
import io.camunda.client.protocol.rest.SearchQueryPageResponse;
import io.camunda.client.protocol.rest.SortOrderEnum;
import io.camunda.client.util.ClientRestTest;
import io.camunda.client.util.RestGatewayService;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class SearchCaseTest extends ClientRestTest {

  @Test
  void shouldSearchCases() {
    // when
    client.newCaseSearchRequest().send().join();

    // then
    final LoggedRequest restRequest = RestGatewayService.getLastRequest();
    assertThat(restRequest.getMethod()).isEqualTo(RequestMethod.POST);
    assertThat(restRequest.getUrl()).isEqualTo("/v2/cases/search");
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getFilter()).isNull();
  }

  @Test
  void shouldSearchCasesWithPagination() {
    // when
    client.newCaseSearchRequest().page(p -> p.limit(5).from(10)).send().join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    final SearchQueryPageRequest page = request.getPage();
    assertThat(page).isNotNull();
    assertThat(page.getLimit()).isEqualTo(5);
    assertThat(page.getFrom()).isEqualTo(10);
  }

  @Test
  void shouldSearchCasesWithCaseKeyFilter() {
    // when
    client.newCaseSearchRequest().filter(f -> f.caseKey(1234L)).send().join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getFilter().getCaseKey().get$Eq()).isEqualTo("1234");
  }

  @Test
  void shouldSearchCasesWithAdvancedCaseKeyFilter() {
    // when
    client
        .newCaseSearchRequest()
        .filter(f -> f.caseKey(k -> k.in(1L, 2L).notIn(3L).exists(true)))
        .send()
        .join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getFilter().getCaseKey().get$In()).containsExactly("1", "2");
    assertThat(request.getFilter().getCaseKey().get$NotIn()).containsExactly("3");
    assertThat(request.getFilter().getCaseKey().get$Exists()).isTrue();
  }

  @Test
  void shouldSearchCasesWithProcessInstanceKeyFilter() {
    // when
    client.newCaseSearchRequest().filter(f -> f.processInstanceKey(9000L)).send().join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getFilter().getProcessInstanceKey().get$Eq()).isEqualTo("9000");
  }

  @Test
  void shouldSearchCasesWithAdvancedProcessInstanceKeyFilter() {
    // when
    client
        .newCaseSearchRequest()
        .filter(f -> f.processInstanceKey(k -> k.in(7L, 8L)))
        .send()
        .join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getFilter().getProcessInstanceKey().get$In()).containsExactly("7", "8");
  }

  @Test
  void shouldSearchCasesWithStringFilters() {
    // when
    client
        .newCaseSearchRequest()
        .filter(
            f ->
                f.processDefinitionId("testProcess")
                    .tenantId("tenantA")
                    .businessId("order-123")
                    .title(t -> t.like("Order*")))
        .send()
        .join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getFilter().getProcessDefinitionId().get$Eq()).isEqualTo("testProcess");
    assertThat(request.getFilter().getTenantId().get$Eq()).isEqualTo("tenantA");
    assertThat(request.getFilter().getBusinessId().get$Eq()).isEqualTo("order-123");
    assertThat(request.getFilter().getTitle().get$Like()).isEqualTo("Order*");
  }

  @Test
  void shouldSearchCasesWithStateFilter() {
    // when
    client.newCaseSearchRequest().filter(f -> f.state(CaseState.ACTIVE)).send().join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getFilter().getState().get$Eq()).isEqualTo(CaseStateEnum.ACTIVE);
  }

  @Test
  void shouldSearchCasesWithAdvancedStateFilter() {
    // when
    client
        .newCaseSearchRequest()
        .filter(f -> f.state(s -> s.in(CaseState.ACTIVE, CaseState.SUSPENDED)))
        .send()
        .join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getFilter().getState().get$In())
        .containsExactly(CaseStateEnum.ACTIVE, CaseStateEnum.SUSPENDED);
  }

  @Test
  void shouldSearchCasesWithStagesFilter() {
    // given
    final List<Consumer<CaseStageFilter>> stageFilters =
        Arrays.asList(
            s -> s.elementId("review").state(CaseStageState.ACTIVE),
            s -> s.elementId(e -> e.like("appr*")).state(s2 -> s2.in(CaseStageState.COMPLETED)));

    // when
    client.newCaseSearchRequest().filter(f -> f.stages(stageFilters)).send().join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getFilter().getStages()).hasSize(2);
    assertThat(request.getFilter().getStages().get(0).getElementId().get$Eq()).isEqualTo("review");
    assertThat(request.getFilter().getStages().get(0).getState().get$Eq())
        .isEqualTo(CaseStageStateEnum.ACTIVE);
    assertThat(request.getFilter().getStages().get(1).getElementId().get$Like()).isEqualTo("appr*");
    assertThat(request.getFilter().getStages().get(1).getState().get$In())
        .containsExactly(CaseStageStateEnum.COMPLETED);
  }

  @Test
  void shouldSearchCasesWithFullSorting() {
    // when
    client
        .newCaseSearchRequest()
        .sort(
            s ->
                s.caseKey()
                    .asc()
                    .processInstanceKey()
                    .desc()
                    .processDefinitionId()
                    .asc()
                    .tenantId()
                    .desc()
                    .businessId()
                    .asc()
                    .title()
                    .desc()
                    .state()
                    .asc())
        .send()
        .join();

    // then
    final CaseSearchQuery request = gatewayService.getLastRequest(CaseSearchQuery.class);
    assertThat(request.getSort())
        .as("sort fields and orders")
        .extracting(CaseSearchQuerySortRequest::getField, CaseSearchQuerySortRequest::getOrder)
        .containsExactly(
            tuple(CaseSearchQuerySortRequest.FieldEnum.CASE_KEY, SortOrderEnum.ASC),
            tuple(CaseSearchQuerySortRequest.FieldEnum.PROCESS_INSTANCE_KEY, SortOrderEnum.DESC),
            tuple(CaseSearchQuerySortRequest.FieldEnum.PROCESS_DEFINITION_ID, SortOrderEnum.ASC),
            tuple(CaseSearchQuerySortRequest.FieldEnum.TENANT_ID, SortOrderEnum.DESC),
            tuple(CaseSearchQuerySortRequest.FieldEnum.BUSINESS_ID, SortOrderEnum.ASC),
            tuple(CaseSearchQuerySortRequest.FieldEnum.TITLE, SortOrderEnum.DESC),
            tuple(CaseSearchQuerySortRequest.FieldEnum.STATE, SortOrderEnum.ASC));
  }

  @Test
  void shouldMapSearchCasesResponse() {
    // given
    final CaseStageResult first =
        new CaseStageResult()
            .elementId("review")
            .name("Review")
            .start(true)
            .alternative(false)
            .state(CaseStageStateEnum.COMPLETED)
            .nextStageIds(Arrays.asList("approve", "reject"));
    final CaseStageResult second =
        new CaseStageResult()
            .elementId("approve")
            .name("")
            .start(false)
            .alternative(true)
            .state(CaseStageStateEnum.NOT_STARTED)
            .nextStageIds(Collections.emptyList());
    final CaseResult provided =
        new CaseResult()
            .caseKey("42")
            .processInstanceKey("10")
            .processDefinitionId("testProcess")
            .tenantId("<default>")
            .businessId("order-123")
            .title("Order 123")
            .state(CaseStateEnum.ACTIVE)
            .stages(Arrays.asList(first, second));

    gatewayService.onCaseSearchRequest(
        new CaseSearchQueryResult()
            .page(new SearchQueryPageResponse().totalItems(1L).hasMoreTotalItems(false))
            .items(Collections.singletonList(provided)));

    // when
    final SearchResponse<Case> result = client.newCaseSearchRequest().send().join();

    // then
    assertSoftly(
        softly -> {
          softly.assertThat(result.page().totalItems()).isEqualTo(1);
          softly.assertThat(result.items()).hasSize(1);

          final Case item = result.items().get(0);
          softly.assertThat(item.getCaseKey()).as("caseKey").isEqualTo(42L);
          softly.assertThat(item.getProcessInstanceKey()).as("processInstanceKey").isEqualTo(10L);
          softly
              .assertThat(item.getProcessDefinitionId())
              .as("processDefinitionId")
              .isEqualTo("testProcess");
          softly.assertThat(item.getTenantId()).as("tenantId").isEqualTo("<default>");
          softly.assertThat(item.getBusinessId()).as("businessId").isEqualTo("order-123");
          softly.assertThat(item.getTitle()).as("title").isEqualTo("Order 123");
          softly.assertThat(item.getState()).as("state").isEqualTo(CaseState.ACTIVE);
          softly.assertThat(item.getStages()).as("stages").hasSize(2);

          final CaseStage stage = item.getStages().get(0);
          softly.assertThat(stage.getElementId()).as("stage.elementId").isEqualTo("review");
          softly.assertThat(stage.getName()).as("stage.name").isEqualTo("Review");
          softly.assertThat(stage.isStart()).as("stage.start").isTrue();
          softly.assertThat(stage.isAlternative()).as("stage.alternative").isFalse();
          softly.assertThat(stage.getState()).as("stage.state").isEqualTo(CaseStageState.COMPLETED);
          softly
              .assertThat(stage.getNextStageIds())
              .as("stage.nextStageIds")
              .containsExactly("approve", "reject");

          final CaseStage alternative = item.getStages().get(1);
          softly.assertThat(alternative.getElementId()).isEqualTo("approve");
          softly.assertThat(alternative.getName()).isEmpty();
          softly.assertThat(alternative.isStart()).isFalse();
          softly.assertThat(alternative.isAlternative()).isTrue();
          softly.assertThat(alternative.getState()).isEqualTo(CaseStageState.NOT_STARTED);
          softly.assertThat(alternative.getNextStageIds()).isEmpty();
        });
  }

  @Test
  void shouldMapSearchCasesResponseWithoutOptionalFields() {
    // given
    gatewayService.onCaseSearchRequest(
        new CaseSearchQueryResult()
            .page(new SearchQueryPageResponse().totalItems(1L).hasMoreTotalItems(false))
            .items(
                Collections.singletonList(
                    new CaseResult()
                        .caseKey("42")
                        .processInstanceKey("10")
                        .processDefinitionId("testProcess")
                        .tenantId("<default>")
                        .state(CaseStateEnum.COMPLETED)
                        .stages(Collections.emptyList()))));

    // when
    final SearchResponse<Case> result = client.newCaseSearchRequest().send().join();

    // then
    final Case item = result.items().get(0);
    assertThat(item.getBusinessId()).isNull();
    assertThat(item.getTitle()).isNull();
    assertThat(item.getStages()).isEmpty();
  }
}
