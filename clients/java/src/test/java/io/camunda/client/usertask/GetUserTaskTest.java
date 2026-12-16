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

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.camunda.client.api.search.response.UserTask;
import io.camunda.client.protocol.rest.UserTaskResult;
import io.camunda.client.util.ClientRestTest;
import io.camunda.client.util.RestGatewayPaths;
import java.time.OffsetDateTime;
import java.util.Collections;
import org.instancio.Instancio;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class GetUserTaskTest extends ClientRestTest {
  @Test
  void shouldGetUserTask() {
    // given
    final long userTaskKey = 1L;
    gatewayService.onUserTaskRequest(
        userTaskKey,
        Instancio.create(UserTaskResult.class)
            .formKey("1")
            .elementInstanceKey("2")
            .processDefinitionKey("3")
            .processInstanceKey("4")
            .userTaskKey("5")
            .name("Review order")
            .displayName("Order A12")
            .creationDate(OffsetDateTime.now().toString())
            .completionDate(OffsetDateTime.now().toString())
            .dueDate(OffsetDateTime.now().toString())
            .followUpDate(OffsetDateTime.now().toString())
            .rootProcessInstanceKey("6")
            .variables(Collections.emptyList()));

    // when
    final UserTask response = client.newUserTaskGetRequest(userTaskKey).send().join();

    // then
    final LoggedRequest request = gatewayService.getLastRequest();
    assertThat(request.getUrl()).isEqualTo(RestGatewayPaths.getUserTaskUrl(userTaskKey));
    assertThat(request.getMethod()).isEqualTo(RequestMethod.GET);
    assertThat(response.getName()).isEqualTo("Review order");
    assertThat(response.getDisplayName()).isEqualTo("Order A12");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"{\"name\":\"Review order\",\"displayName\":null}", "{\"name\":\"Review order\"}"})
  void shouldReturnNullWhenDisplayNameIsNotSet(final String responseBody) {
    // given
    final long userTaskKey = 2L;
    WireMock.stubFor(
        WireMock.get(RestGatewayPaths.getUserTaskUrl(userTaskKey))
            .willReturn(WireMock.okJson(responseBody)));

    // when
    final UserTask response = client.newUserTaskGetRequest(userTaskKey).send().join();

    // then
    assertThat(response.getDisplayName()).isNull();
  }

  @Test
  void shouldReturnNoVariablesForUserTask() {
    // given
    final long userTaskKey = 1L;
    gatewayService.onUserTaskRequest(
        userTaskKey, new UserTaskResult().userTaskKey("5").variables(Collections.emptyList()));

    // when
    final UserTask userTask = client.newUserTaskGetRequest(userTaskKey).send().join();

    // then
    assertThat(userTask.getUserTaskKey()).isEqualTo(5L);
    assertThat(userTask.getVariables()).isEmpty();
  }
}
