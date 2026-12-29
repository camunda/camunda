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

import io.camunda.client.protocol.rest.SortOrderEnum;
import io.camunda.client.protocol.rest.UserTaskEffectiveVariableSearchQueryRequest;
import io.camunda.client.protocol.rest.UserTaskVariableSearchQuerySortRequest;
import io.camunda.client.util.ClientRestTest;
import org.junit.jupiter.api.Test;

public final class SearchUserTaskEffectiveVariableTest extends ClientRestTest {

  @Test
  void shouldSearchEffectiveVariables() {
    final long userTaskKey = 1L;

    // when
    client.newUserTaskEffectiveVariableSearchRequest(userTaskKey).send().join();

    // then
    final UserTaskEffectiveVariableSearchQueryRequest request =
        gatewayService.getLastRequest(UserTaskEffectiveVariableSearchQueryRequest.class);
    assertThat(request.getFilter()).isNull();
  }

  @Test
  void shouldSortByVariableKey() {
    // when
    client
        .newUserTaskEffectiveVariableSearchRequest(1L)
        .sort(s -> s.variableKey().asc())
        .send()
        .join();

    // then
    final UserTaskEffectiveVariableSearchQueryRequest request =
        gatewayService.getLastRequest(UserTaskEffectiveVariableSearchQueryRequest.class);
    assertThat(request.getSort())
        .singleElement()
        .satisfies(
            sort -> {
              assertThat(sort.getField())
                  .isEqualTo(UserTaskVariableSearchQuerySortRequest.FieldEnum.VARIABLE_KEY);
              assertThat(sort.getOrder()).isEqualTo(SortOrderEnum.ASC);
            });
  }
}
