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
package io.camunda.client.search;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.client.util.ClientRestTest;
import java.io.IOException;
import java.util.Collections;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * {@code $or} was added to these filters after the gateway started rejecting unknown properties
 * (8.8), so a client must leave it out of the request unless {@code orFilters(...)} is used;
 * otherwise every search from a newer client fails with a 400 against a cluster that does not know
 * {@code $or} yet. The generated models start a non-nullable optional array as an empty list, which
 * is always serialized, and request arrays must not be {@code nullable} (see the {@code
 * no-nullable-request-properties} Spectral rule), so each filter implementation clears it instead.
 */
public class OrFilterBackwardCompatibilityTest extends ClientRestTest {

  private static final ObjectMapper JSON = new ObjectMapper();

  static Stream<Arguments> searchesWithoutOrFilters() {
    return Stream.of(
        search(
            "process definitions",
            c ->
                c.newProcessDefinitionSearchRequest()
                    .filter(f -> f.processDefinitionId("process"))
                    .send()
                    .join()),
        search(
            "process definition element statistics",
            c ->
                c.newProcessDefinitionElementStatisticsRequest(1L)
                    .filter(f -> f.tenantId("tenant"))
                    .send()
                    .join()),
        search(
            "process instances",
            c ->
                c.newProcessInstanceSearchRequest()
                    .filter(f -> f.processDefinitionId("process"))
                    .send()
                    .join()),
        search(
            "element instances",
            c ->
                c.newElementInstanceSearchRequest().filter(f -> f.elementId("task")).send().join()),
        search(
            "user tasks",
            c -> c.newUserTaskSearchRequest().filter(f -> f.assignee("demo")).send().join()),
        search(
            "groups",
            c -> c.newGroupsSearchRequest().filter(f -> f.groupId("group")).send().join()),
        search(
            "users", c -> c.newUsersSearchRequest().filter(f -> f.username("user")).send().join()),
        search("roles", c -> c.newRolesSearchRequest().filter(f -> f.roleId("role")).send().join()),
        search(
            "mapping rules",
            c ->
                c.newMappingRulesSearchRequest()
                    .filter(f -> f.mappingRuleId("rule"))
                    .send()
                    .join()));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("searchesWithoutOrFilters")
  void shouldNotSendOrWhenOrFiltersAreNotUsed(
      final String name, final Consumer<CamundaClient> search) throws IOException {
    // when
    search.accept(client);

    // then
    final JsonNode filter = filterNode();
    assertThat(filter).isNotNull();
    assertThat(filter.has("$or")).isFalse();
  }

  @Test
  void shouldStillSendOrWhenOrFiltersAreUsed() throws IOException {
    // when
    client
        .newProcessDefinitionSearchRequest()
        .filter(f -> f.orFilters(Collections.singletonList(o -> o.processDefinitionId("process"))))
        .send()
        .join();

    // then
    final JsonNode or = filterNode().get("$or");
    assertThat(or.isArray()).isTrue();
    assertThat(or).hasSize(1);
  }

  private static Arguments search(final String name, final Consumer<CamundaClient> search) {
    return Arguments.of(name, search);
  }

  private JsonNode filterNode() throws IOException {
    final String body = gatewayService.getLastRequest().getBodyAsString();
    return JSON.readTree(body).get("filter");
  }
}
