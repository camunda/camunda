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
package io.camunda.client.usertask;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.client.api.search.filter.UserTaskFilterBase;
import io.camunda.client.api.search.filter.builder.BasicLongProperty;
import io.camunda.client.api.search.filter.builder.StringProperty;
import io.camunda.client.api.search.filter.builder.UserTaskStateProperty;
import io.camunda.client.api.search.response.SearchResponse;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.client.api.search.response.Variable;
import io.camunda.client.protocol.rest.BasicStringFilterProperty;
import io.camunda.client.protocol.rest.FormResult;
import io.camunda.client.protocol.rest.IntegerFilterProperty;
import io.camunda.client.protocol.rest.SearchQueryPageResponse;
import io.camunda.client.protocol.rest.StringFilterProperty;
import io.camunda.client.protocol.rest.UserTaskFilter;
import io.camunda.client.protocol.rest.UserTaskResult;
import io.camunda.client.protocol.rest.UserTaskSearchQuery;
import io.camunda.client.protocol.rest.UserTaskSearchQueryResult;
import io.camunda.client.protocol.rest.UserTaskStateEnum;
import io.camunda.client.protocol.rest.UserTaskStateFilterProperty;
import io.camunda.client.protocol.rest.VariableSearchResult;
import io.camunda.client.protocol.rest.VariableValueFilterProperty;
import io.camunda.client.util.ClientRestTest;
import java.lang.reflect.Modifier;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.instancio.Instancio;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

public final class SearchUserTaskTest extends ClientRestTest {

  @Test
  void shouldSearchUserTask() {
    // when
    client.newUserTaskSearchRequest().send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter()).isNull();
  }

  @Test
  void shouldReturnUserTaskDisplayNames() {
    // given
    gatewayService.onUserTaskSearchRequest(
        new UserTaskSearchQueryResult()
            .page(new SearchQueryPageResponse().totalItems(2L))
            .addItemsItem(
                new UserTaskResult().userTaskKey("1").name("Review order").displayName("Order A12"))
            .addItemsItem(new UserTaskResult().userTaskKey("2").name("Review order")));

    // when
    final SearchResponse<UserTask> response = client.newUserTaskSearchRequest().send().join();

    // then
    assertThat(response.items())
        .extracting(UserTask::getName, UserTask::getDisplayName)
        .containsExactly(tuple("Review order", "Order A12"), tuple("Review order", null));
  }

  @Test
  void shouldSearchUserTaskByAssignee() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.assignee("demo")).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getAssignee().get$Eq()).isEqualTo("demo");
  }

  @Test
  void shouldSearchUserTaskByAssigneeStringFilter() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.assignee(b -> b.neq("that"))).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getAssignee().get$Neq()).isEqualTo("that");
  }

  @Test
  void shouldSearchUserTaskByBusinessId() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.businessId("order-42")).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getBusinessId().get$Eq()).isEqualTo("order-42");
  }

  @Test
  void shouldSearchUserTaskByBusinessIdStringFilter() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.businessId(b -> b.like("order-*")))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getBusinessId().get$Like()).isEqualTo("order-*");
  }

  @Test
  void shouldSearchUserTaskSortByBusinessId() {
    // when
    client.newUserTaskSearchRequest().sort(s -> s.businessId().desc()).send().join();

    // then
    final LoggedRequest request = gatewayService.getLastRequest();
    assertThat(request.getBodyAsString())
        .contains("\"sort\":[{\"field\":\"businessId\",\"order\":\"DESC\"}]");
  }

  @Test
  void shouldSearchUserTaskByName() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.name("myTask")).send().join();

    // then
    final JsonNode filter = gatewayService.getLastRequest(JsonNode.class).path("filter");
    assertThat(filter.path("name").textValue()).isEqualTo("myTask");
    assertThat(filter.has("displayName")).isFalse();
  }

  @Test
  void shouldSearchUserTaskByNameStringFilter() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.name(b -> b.neq("otherTask"))).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getName().get$Neq()).isEqualTo("otherTask");
  }

  @Test
  void shouldSearchUserTaskByDisplayName() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.displayName("Order A12")).send().join();

    // then
    final JsonNode filter = gatewayService.getLastRequest(JsonNode.class).path("filter");
    assertThat(filter.path("displayName").textValue()).isEqualTo("Order A12");
    assertThat(filter.has("name")).isFalse();
  }

  @Test
  void shouldSearchUserTaskByDisplayNameUsingAdvancedFilter() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.displayName(p -> p.like("Order *")))
        .send()
        .join();

    // then
    final JsonNode request = gatewayService.getLastRequest(JsonNode.class);
    assertThat(request.at("/filter/displayName/$like").textValue()).isEqualTo("Order *");
  }

  @Test
  void shouldSearchUserTaskByDisplayNameInOrFilter() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.orFilters(Collections.singletonList(o -> o.displayName("Order A12"))))
        .send()
        .join();

    // then
    final JsonNode request = gatewayService.getLastRequest(JsonNode.class);
    assertThat(request.at("/filter/$or/0/displayName").textValue()).isEqualTo("Order A12");
  }

  @Test
  void shouldSortUserTasksByDisplayName() {
    // when
    client.newUserTaskSearchRequest().sort(s -> s.displayName().desc()).send().join();

    // then
    final JsonNode request = gatewayService.getLastRequest(JsonNode.class);
    assertThat(request.at("/sort/0/field").textValue()).isEqualTo("displayName");
    assertThat(request.at("/sort/0/order").textValue()).isEqualTo("DESC");
  }

  @Test
  void shouldSearchUserTaskByState() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.state(UserTaskState.COMPLETED)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getState().get$Eq()).isEqualTo(UserTaskStateEnum.COMPLETED);
  }

  @Test
  void shouldSearchUserTaskByIsSuspended() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.isSuspended(true)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getIsSuspended()).isTrue();
  }

  static Stream<Arguments> provideStateFilters() {
    return Stream.of(
        stateFilterCase(
            "eq:CANCELING",
            f -> f.eq(UserTaskState.CANCELING),
            f -> assertThat(f.get$Eq()).isEqualTo(UserTaskStateEnum.CANCELING)),
        stateFilterCase(
            "neq:COMPLETED",
            f -> f.neq(UserTaskState.COMPLETED),
            f -> assertThat(f.get$Neq()).isEqualTo(UserTaskStateEnum.COMPLETED)),
        stateFilterCase(
            "exists:true", f -> f.exists(true), f -> assertThat(f.get$Exists()).isTrue()),
        stateFilterCase(
            "exists:false", f -> f.exists(false), f -> assertThat(f.get$Exists()).isFalse()),
        stateFilterCase(
            "in:[ASSIGNING,UPDATING]",
            f -> f.in(UserTaskState.ASSIGNING, UserTaskState.UPDATING),
            f ->
                assertThat(f.get$In())
                    .containsExactly(UserTaskStateEnum.ASSIGNING, UserTaskStateEnum.UPDATING)),
        stateFilterCase(
            "like:CREAT*",
            f -> f.like("CREAT*"),
            f -> assertThat(f.get$Like()).isEqualTo("CREAT*")));
  }

  private static Arguments stateFilterCase(
      final String filterLabel,
      final Consumer<UserTaskStateProperty> filter,
      final Consumer<UserTaskStateFilterProperty> assertion) {
    return Arguments.of(
        Named.of("state(" + filterLabel + ")", filter),
        Named.of("assert " + filterLabel, assertion));
  }

  @ParameterizedTest(name = "[{index}] should apply {0}")
  @MethodSource("provideStateFilters")
  @DisplayName("Should search user tasks by state using advanced filters")
  void shouldSearchUserTasksByStateUsingAdvancedFilter(
      final Consumer<UserTaskStateProperty> filter,
      final Consumer<UserTaskStateFilterProperty> assertion) {

    // when
    client.newUserTaskSearchRequest().filter(f -> f.state(filter)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getState()).isNotNull().satisfies(assertion);
  }

  @Test
  void shouldSearchUserTaskByKey() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.userTaskKey(12345L)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getUserTaskKey()).isEqualTo("12345");
  }

  @Test
  void shouldSearchUserTaskByTaskDefinitionId() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.elementId("task-def-id")).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getElementId()).isEqualTo("task-def-id");
  }

  @Test
  void shouldSearchUserTaskByCandidateGroup() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.candidateGroup("group1")).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCandidateGroup().get$Eq()).isEqualTo("group1");
  }

  @Test
  void shouldSearchUserTaskByCandidateUser() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.candidateUser("user1")).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCandidateUser().get$Eq()).isEqualTo("user1");
  }

  static Stream<Arguments> provideBpmnProcessIdFilters() {
    return Stream.of(
        stringFilterCase(
            "eq:my-process",
            b -> b.eq("my-process"),
            f -> assertThat(f.get$Eq()).isEqualTo("my-process")),
        stringFilterCase(
            "neq:my-process",
            b -> b.neq("my-process"),
            f -> assertThat(f.get$Neq()).isEqualTo("my-process")),
        stringFilterCase(
            "exists:true", b -> b.exists(true), f -> assertThat(f.get$Exists()).isTrue()),
        stringFilterCase(
            "exists:false", b -> b.exists(false), f -> assertThat(f.get$Exists()).isFalse()),
        stringFilterCase(
            "in:[proc-a,proc-b]",
            b -> b.in("proc-a", "proc-b"),
            f -> assertThat(f.get$In()).containsExactly("proc-a", "proc-b")),
        stringFilterCase(
            "like:my-proc*",
            b -> b.like("my-proc*"),
            f -> assertThat(f.get$Like()).isEqualTo("my-proc*")));
  }

  private static Arguments stringFilterCase(
      final String label,
      final Consumer<StringProperty> filter,
      final Consumer<StringFilterProperty> assertion) {
    return Arguments.of(Named.of(label, filter), Named.of("assert " + label, assertion));
  }

  @ParameterizedTest(name = "[{index}] should apply {0}")
  @MethodSource("provideBpmnProcessIdFilters")
  @DisplayName("Should search user tasks by bpmnProcessId using advanced filters")
  void shouldSearchUserTasksByBpmnProcessIdUsingAdvancedFilter(
      final Consumer<StringProperty> filter, final Consumer<StringFilterProperty> assertion) {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.bpmnProcessId(filter)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getProcessDefinitionId()).isNotNull().satisfies(assertion);
  }

  @Test
  void shouldSearchUserTaskByBpmnProcessId() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.bpmnProcessId("my-process")).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getProcessDefinitionId().get$Eq()).isEqualTo("my-process");
  }

  @Test
  void shouldSearchUserTaskByProcessDefinitionKey() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.processDefinitionKey(123L)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getProcessDefinitionKey().get$Eq()).isEqualTo("123");
  }

  @Test
  void shouldSearchUserTaskByProcessInstanceKey() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.processInstanceKey(456L)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getProcessInstanceKey().get$Eq()).isEqualTo("456");
  }

  @Test
  void shouldSearchUserTaskByRootProcessInstanceKey() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.rootProcessInstanceKey(456L)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getRootProcessInstanceKey().get$Eq()).isEqualTo("456");
  }

  @ParameterizedTest(name = "[{index}] should apply {0}")
  @MethodSource("provideKeyFilters")
  @DisplayName("Should search user tasks by rootProcessInstanceKey using advanced filters")
  void shouldSearchUserTasksByRootProcessInstanceKeyUsingAdvancedFilter(
      final Consumer<BasicLongProperty> filter,
      final Consumer<BasicStringFilterProperty> assertion) {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.rootProcessInstanceKey(filter)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getRootProcessInstanceKey()).isNotNull().satisfies(assertion);
  }

  @Test
  void shouldSearchUserTaskByRootProcessInstanceKeyInOrFilter() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.orFilters(Collections.singletonList(o -> o.rootProcessInstanceKey(789L))))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().get$Or())
        .singleElement()
        .satisfies(o -> assertThat(o.getRootProcessInstanceKey().get$Eq()).isEqualTo("789"));
  }

  static Stream<Arguments> provideKeyFilters() {
    return Stream.of(
        longKeyFilterCase("eq:123", b -> b.eq(123L), f -> assertThat(f.get$Eq()).isEqualTo("123")),
        longKeyFilterCase(
            "neq:123", b -> b.neq(123L), f -> assertThat(f.get$Neq()).isEqualTo("123")),
        longKeyFilterCase(
            "exists:true", b -> b.exists(true), f -> assertThat(f.get$Exists()).isTrue()),
        longKeyFilterCase(
            "exists:false", b -> b.exists(false), f -> assertThat(f.get$Exists()).isFalse()),
        longKeyFilterCase(
            "in:[123,456]",
            b -> b.in(123L, 456L),
            f -> assertThat(f.get$In()).containsExactly("123", "456")),
        longKeyFilterCase(
            "notIn:[123,456]",
            b -> b.notIn(123L, 456L),
            f -> assertThat(f.get$NotIn()).containsExactly("123", "456")));
  }

  private static Arguments longKeyFilterCase(
      final String label,
      final Consumer<BasicLongProperty> filter,
      final Consumer<BasicStringFilterProperty> assertion) {
    return Arguments.of(Named.of(label, filter), Named.of("assert " + label, assertion));
  }

  @ParameterizedTest(name = "[{index}] should apply {0}")
  @MethodSource("provideKeyFilters")
  @DisplayName("Should search user tasks by processDefinitionKey using advanced filters")
  void shouldSearchUserTasksByProcessDefinitionKeyUsingAdvancedFilter(
      final Consumer<BasicLongProperty> filter,
      final Consumer<BasicStringFilterProperty> assertion) {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.processDefinitionKey(filter)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getProcessDefinitionKey()).isNotNull().satisfies(assertion);
  }

  @ParameterizedTest(name = "[{index}] should apply {0}")
  @MethodSource("provideKeyFilters")
  @DisplayName("Should search user tasks by processInstanceKey using advanced filters")
  void shouldSearchUserTasksByProcessInstanceKeyUsingAdvancedFilter(
      final Consumer<BasicLongProperty> filter,
      final Consumer<BasicStringFilterProperty> assertion) {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.processInstanceKey(filter)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getProcessInstanceKey()).isNotNull().satisfies(assertion);
  }

  @Test
  void shouldSearchUserTaskByTenantId() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.tenantId("tenant1")).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getTenantId().get$Eq()).isEqualTo("tenant1");
  }

  @Test
  void shouldSearchUserTaskByPriority() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.priority(10)).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getPriority().get$Eq()).isEqualTo(10);
  }

  @Test
  void shouldSearchUserTaskByTags() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.tags("urgent", "vip")).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getTags()).containsExactlyInAnyOrder("urgent", "vip");
  }

  @Test
  void shouldSearchUserTaskByPriorityLongFilter() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.priority(b -> b.gt(1).lt(10))).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    final UserTaskFilter filter = request.getFilter();
    assertThat(filter).isNotNull();
    final IntegerFilterProperty priority = filter.getPriority();
    assertThat(priority).isNotNull();
    assertThat(priority.get$Gt()).isEqualTo(1);
    assertThat(priority.get$Lt()).isEqualTo(10);
  }

  @Test
  void shouldSearchUserTaskByProcessInstanceVariable() {
    // when
    final VariableValueFilterProperty userTaskVariableFilterProperty =
        new VariableValueFilterProperty()
            .name("test")
            .value(new StringFilterProperty().$eq("test"));
    final ArrayList<VariableValueFilterProperty> listFilter = new ArrayList<>();

    listFilter.add(userTaskVariableFilterProperty);

    client
        .newUserTaskSearchRequest()
        .filter(f -> f.processInstanceVariables(Collections.singletonMap("test", "test")))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getProcessInstanceVariables()).isEqualTo(listFilter);
  }

  @Test
  void shouldSearchUserTaskByLocalVariable() {
    // when
    final VariableValueFilterProperty userTaskVariableFilterProperty =
        new VariableValueFilterProperty()
            .name("test")
            .value(new StringFilterProperty().$eq("test"));
    final ArrayList<VariableValueFilterProperty> listFilter = new ArrayList<>();

    listFilter.add(userTaskVariableFilterProperty);

    client
        .newUserTaskSearchRequest()
        .filter(f -> f.localVariables(Collections.singletonMap("test", "test")))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getLocalVariables()).isEqualTo(listFilter);
  }

  @Test
  void shouldReturnFormByUserTaskKey() {
    // given
    final long userTaskKey = 1L;
    gatewayService.onUserTaskFormRequest(
        userTaskKey, Instancio.create(FormResult.class).formKey("1"));

    // when
    client.newUserTaskGetFormRequest(userTaskKey).send().join();

    // then
    final LoggedRequest request = gatewayService.getLastRequest();
    assertThat(request.getUrl()).isEqualTo("/v2/user-tasks/" + userTaskKey + "/form");
    assertThat(request.getMethod()).isEqualTo(RequestMethod.GET);
  }

  @Test
  void shouldReturnUserTaskByCreationDateExists() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.creationDate(b -> b.exists(true)))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCreationDate().get$Exists()).isTrue();
  }

  @Test
  void shouldReturnUserTaskByCreationDateNotExists() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.creationDate(b -> b.exists(false)))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCreationDate().get$Exists()).isFalse();
  }

  @Test
  void shouldReturnUserTaskByCreationDateGt() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.creationDate(b -> b.gt(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCreationDate().get$Gt()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByCreationDateLt() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.creationDate(b -> b.lt(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCreationDate().get$Lt()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByCreationDateGte() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.creationDate(b -> b.gte(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCreationDate().get$Gte()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByCreationDateLte() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.creationDate(b -> b.lte(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCreationDate().get$Lte()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByCreationDateEq() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.creationDate(b -> b.eq(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCreationDate().get$Eq()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByCompletionDateGte() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.completionDate(b -> b.gte(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCompletionDate().get$Gte()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByCompletionDateLte() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.completionDate(b -> b.lte(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCompletionDate().get$Lte()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByCompletionDateGteLte() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(
            f ->
                f.completionDate(
                    b -> b.gte(OffsetDateTime.now().minusDays(3)).lte(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCompletionDate().get$Lte()).isNotNull();
    assertThat(request.getFilter().getCompletionDate().get$Gte()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByCompletionDateGtLt() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(
            f ->
                f.completionDate(
                    b -> b.gt(OffsetDateTime.now().minusDays(3)).lt(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getCompletionDate().get$Lt()).isNotNull();
    assertThat(request.getFilter().getCompletionDate().get$Gt()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByDueDateExists() {
    // when
    client.newUserTaskSearchRequest().filter(f -> f.dueDate(b -> b.exists(true))).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getDueDate().get$Exists()).isTrue();
  }

  @Test
  void shouldReturnUserTaskByDueDateGt() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.dueDate(b -> b.gt(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getDueDate().get$Gt()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByDueDateLt() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.dueDate(b -> b.lt(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getDueDate().get$Lt()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByDueDateGteLte() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(
            f -> f.dueDate(b -> b.gte(OffsetDateTime.now().minusDays(5)).lte(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getDueDate().get$Gte()).isNotNull();
    assertThat(request.getFilter().getDueDate().get$Lte()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByFollowUpDateExists() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.followUpDate(b -> b.exists(true)))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getFollowUpDate().get$Exists()).isTrue();
  }

  @Test
  void shouldReturnUserTaskByFollowUpDateGt() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.followUpDate(b -> b.gt(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getFollowUpDate().get$Gt()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByFollowUpDateLt() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(f -> f.followUpDate(b -> b.lt(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getFollowUpDate().get$Lt()).isNotNull();
  }

  @Test
  void shouldReturnUserTaskByFollowUpDateGteLte() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(
            f ->
                f.followUpDate(
                    b -> b.gte(OffsetDateTime.now().minusDays(10)).lte(OffsetDateTime.now())))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getFilter().getFollowUpDate().get$Gte()).isNotNull();
    assertThat(request.getFilter().getFollowUpDate().get$Lte()).isNotNull();
  }

  @Test
  void shouldSearchUserTaskWithOrOperatorFilters() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(
            f ->
                f.assignee("user1")
                    .orFilters(
                        Arrays.asList(
                            f1 -> f1.candidateGroup("groupA"), f2 -> f2.candidateUser("user2"))))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    final UserTaskFilter filter = request.getFilter();
    assertThat(filter).isNotNull();
    assertThat(filter.getAssignee().get$Eq()).isEqualTo("user1");
    assertThat(filter.get$Or()).isNotNull();
    assertThat(filter.get$Or()).hasSize(2);
    assertThat(filter.get$Or().get(0).getCandidateGroup().get$Eq()).isEqualTo("groupA");
    assertThat(filter.get$Or().get(1).getCandidateUser().get$Eq()).isEqualTo("user2");
  }

  @Test
  void shouldSearchUserTaskByIsSuspendedInOrFilters() {
    // when
    client
        .newUserTaskSearchRequest()
        .filter(
            f -> f.orFilters(Arrays.asList(f1 -> f1.isSuspended(true), f2 -> f2.assignee("user1"))))
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    final UserTaskFilter filter = request.getFilter();
    assertThat(filter.get$Or()).hasSize(2);
    assertThat(filter.get$Or().get(0).getIsSuspended()).isTrue();
    assertThat(filter.get$Or().get(1).getIsSuspended()).isNull();
  }

  @Test
  void shouldNotSendIncludeVariablesUnlessSet() {
    // when
    client.newUserTaskSearchRequest().send().join();

    // then
    assertThat(gatewayService.getLastRequest().getBodyAsString())
        .doesNotContain("includeVariables");
  }

  @Test
  void shouldSearchUserTaskIncludingVariablesFromList() {
    // when
    client.newUserTaskSearchRequest().includeVariables(Arrays.asList("a", "b")).send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getIncludeVariables()).containsExactly("a", "b");
  }

  @Test
  void shouldSearchUserTaskIncludingVariablesFromVarargs() {
    // when
    client.newUserTaskSearchRequest().includeVariables("a", "b").send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getIncludeVariables()).containsExactly("a", "b");
  }

  @Test
  void shouldSendEmptyIncludeVariablesWhenCalledWithoutNames() {
    // when
    client.newUserTaskSearchRequest().includeVariables().send().join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getIncludeVariables()).isNotNull().isEmpty();
    assertThat(gatewayService.getLastRequest().getBodyAsString())
        .contains("\"includeVariables\":[]");
  }

  @Test
  void shouldReplaceIncludedVariablesWhenCalledAgain() {
    // when
    client
        .newUserTaskSearchRequest()
        .includeVariables("a", "b")
        .includeVariables("c")
        .send()
        .join();

    // then
    final UserTaskSearchQuery request = gatewayService.getLastRequest(UserTaskSearchQuery.class);
    assertThat(request.getIncludeVariables()).containsExactly("c");
  }

  @Test
  void shouldMapVariablesOfFoundUserTasks() {
    // given
    gatewayService.onUserTaskSearchRequest(
        searchResult(
            userTask("1")
                .variables(
                    Arrays.asList(
                        new VariableSearchResult()
                            .variableKey("10")
                            .name("order")
                            .value("{\"id\":7}")
                            .isTruncated(false)
                            .scopeKey("20")
                            .processInstanceKey("30")
                            .rootProcessInstanceKey("40")
                            .tenantId("tenant"),
                        new VariableSearchResult()
                            .variableKey("11")
                            .name("notes")
                            .value("{\"text\":\"abc")
                            .isTruncated(true)
                            .scopeKey("21")
                            .processInstanceKey("31")
                            .tenantId("tenant")))));

    // when
    final List<UserTask> tasks =
        client.newUserTaskSearchRequest().includeVariables("order", "notes").send().join().items();

    // then
    final List<Variable> variables = tasks.get(0).getVariables();
    assertThat(variables).hasSize(2);
    final Variable order = variables.get(0);
    assertThat(order.getVariableKey()).isEqualTo(10L);
    assertThat(order.getName()).isEqualTo("order");
    assertThat(order.getValue()).isEqualTo("{\"id\":7}");
    assertThat(order.isTruncated()).isFalse();
    assertThat(order.getScopeKey()).isEqualTo(20L);
    assertThat(order.getProcessInstanceKey()).isEqualTo(30L);
    assertThat(order.getRootProcessInstanceKey()).isEqualTo(40L);
    assertThat(order.getTenantId()).isEqualTo("tenant");
    assertThat(order.getValueAsType(Map.class)).containsEntry("id", 7);
    final Variable notes = variables.get(1);
    assertThat(notes.isTruncated()).isTrue();
    assertThat(notes.getVariableKey()).isEqualTo(11L);
  }

  @Test
  void shouldMapEmptyVariablesToEmptyList() {
    // given
    gatewayService.onUserTaskSearchRequest(
        searchResult(
            userTask("1").variables(Collections.emptyList()), userTask("2").variables(null)));

    // when
    final List<UserTask> tasks = client.newUserTaskSearchRequest().send().join().items();

    // then
    assertThat(tasks).hasSize(2);
    assertThat(tasks).allSatisfy(t -> assertThat(t.getVariables()).isEmpty());
  }

  @Test
  void shouldReturnUnmodifiableVariables() {
    // given
    gatewayService.onUserTaskSearchRequest(
        searchResult(
            userTask("1")
                .variables(
                    Collections.singletonList(
                        new VariableSearchResult().variableKey("10").name("order"))),
            userTask("2").variables(Collections.emptyList())));

    // when
    final List<UserTask> tasks =
        client.newUserTaskSearchRequest().includeVariables("order").send().join().items();

    // then
    assertThat(tasks.get(0).getVariables()).hasSize(1);
    assertThatThrownBy(() -> tasks.get(0).getVariables().clear())
        .isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(() -> tasks.get(1).getVariables().add(null))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  private static UserTaskResult userTask(final String key) {
    return new UserTaskResult().userTaskKey(key);
  }

  private static UserTaskSearchQueryResult searchResult(final UserTaskResult... items) {
    return new UserTaskSearchQueryResult()
        .items(Arrays.asList(items))
        .page(new SearchQueryPageResponse().totalItems((long) items.length));
  }

  @Test
  void shouldHaveMatchingFilterMethodsInBaseAndFullInterfaces() {
    final Set<String> baseMethods = publicMethodSignatures(UserTaskFilterBase.class);
    final Set<String> fullMethods =
        publicMethodSignatures(io.camunda.client.api.search.filter.UserTaskFilter.class);

    // Full interface must contain all base interface methods
    assertThat(fullMethods)
        .withFailMessage("Full interface is missing methods from base interface")
        .containsAll(baseMethods);

    // Full interface may only include orFilters in addition to base methods
    final Set<String> expectedExtras = new HashSet<>();
    expectedExtras.add("orFilters[interface java.util.List]");
    final Set<String> actualExtras = new HashSet<>(fullMethods);
    actualExtras.removeAll(baseMethods);

    assertThat(actualExtras)
        .withFailMessage("Unexpected methods in full interface: %s", actualExtras)
        .isEqualTo(expectedExtras);
  }

  private static Set<String> publicMethodSignatures(final Class<?> clazz) {
    return Arrays.stream(clazz.getMethods())
        .filter(m -> Modifier.isPublic(m.getModifiers()) && !m.isSynthetic())
        .map(m -> m.getName() + Arrays.toString(m.getParameterTypes()))
        .collect(Collectors.toSet());
  }
}
