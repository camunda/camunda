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
package io.camunda.client.elementinstance;

import static io.camunda.client.impl.http.HttpClientFactory.REST_API_PATH;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.tomakehurst.wiremock.http.QueryParameter;
import io.camunda.client.protocol.rest.ElementInstanceEffectiveVariableSearchQueryRequest;
import io.camunda.client.protocol.rest.SortOrderEnum;
import io.camunda.client.protocol.rest.VariableSearchQuerySortRequest;
import io.camunda.client.util.ClientRestTest;
import io.camunda.client.util.RestGatewayService;
import org.junit.jupiter.api.Test;

public final class SearchElementInstanceEffectiveVariableTest extends ClientRestTest {

  @Test
  void shouldSearchEffectiveVariablesOfTheElementInstance() {
    // when
    client.newElementInstanceEffectiveVariableSearchRequest(123L).send().join();

    // then
    assertThat(RestGatewayService.getLastRequest().getUrl())
        .isEqualTo(REST_API_PATH + "/element-instances/123/effective-variables/search");
    assertThat(RestGatewayService.getLastRequest().getQueryParams().get("truncateValues")).isNull();
    final ElementInstanceEffectiveVariableSearchQueryRequest request =
        gatewayService.getLastRequest(ElementInstanceEffectiveVariableSearchQueryRequest.class);
    assertThat(request.getFilter()).isNull();
  }

  @Test
  void shouldSearchEffectiveVariablesWithFilterSortAndPage() {
    // when
    client
        .newElementInstanceEffectiveVariableSearchRequest(123L)
        .filter(f -> f.name("city"))
        .sort(s -> s.name().desc())
        .page(p -> p.from(5).limit(10))
        .send()
        .join();

    // then
    final ElementInstanceEffectiveVariableSearchQueryRequest request =
        gatewayService.getLastRequest(ElementInstanceEffectiveVariableSearchQueryRequest.class);
    assertThat(request.getFilter().getName().get$Eq()).isEqualTo("city");
    assertThat(request.getSort())
        .singleElement()
        .satisfies(
            sort -> {
              assertThat(sort.getField()).isEqualTo(VariableSearchQuerySortRequest.FieldEnum.NAME);
              assertThat(sort.getOrder()).isEqualTo(SortOrderEnum.DESC);
            });
    assertThat(request.getPage().getFrom()).isEqualTo(5);
    assertThat(request.getPage().getLimit()).isEqualTo(10);
  }

  @Test
  void shouldSearchEffectiveVariablesWithFullValues() {
    // when
    client.newElementInstanceEffectiveVariableSearchRequest(123L).withFullValues().send().join();

    // then
    final QueryParameter param =
        RestGatewayService.getLastRequest().getQueryParams().get("truncateValues");
    assertThat(param.isSingleValued()).isTrue();
    assertThat(param.firstValue()).isEqualTo("false");
  }

  @Test
  void shouldSortByVariableKey() {
    // when
    client
        .newElementInstanceEffectiveVariableSearchRequest(1L)
        .sort(s -> s.variableKey().asc())
        .send()
        .join();

    // then
    final ElementInstanceEffectiveVariableSearchQueryRequest request =
        gatewayService.getLastRequest(ElementInstanceEffectiveVariableSearchQueryRequest.class);
    assertThat(request.getSort())
        .singleElement()
        .satisfies(
            sort -> {
              assertThat(sort.getField())
                  .isEqualTo(VariableSearchQuerySortRequest.FieldEnum.VARIABLE_KEY);
              assertThat(sort.getOrder()).isEqualTo(SortOrderEnum.ASC);
            });
  }
}
