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

import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.ok;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.camunda.client.api.search.enums.CaseStageState;
import io.camunda.client.api.search.enums.CaseState;
import io.camunda.client.api.search.response.Case;
import io.camunda.client.protocol.rest.CaseResult;
import io.camunda.client.protocol.rest.CaseStageResult;
import io.camunda.client.protocol.rest.CaseStageStateEnum;
import io.camunda.client.protocol.rest.CaseStateEnum;
import io.camunda.client.util.ClientRestTest;
import io.camunda.client.util.RestGatewayService;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GetCaseTest extends ClientRestTest {

  @Test
  void shouldGetCaseByKeyWithItsStages() {
    // given
    gatewayService.onCaseGetRequest(
        42L,
        new CaseResult()
            .caseKey("42")
            .processInstanceKey("24")
            .processDefinitionId("loan")
            .tenantId("lending")
            .businessId("LA-1")
            .title("Loan application")
            .state(CaseStateEnum.ACTIVE)
            .addStagesItem(
                new CaseStageResult()
                    .elementId("review")
                    .name("Review")
                    .start(true)
                    .alternative(false)
                    .state(CaseStageStateEnum.ACTIVE)
                    .nextStageIds(Collections.singletonList("decision"))));

    // when
    final Case result = client.newCaseGetRequest(42L).execute();

    // then
    final LoggedRequest request = RestGatewayService.getLastRequest();
    assertThat(request.getMethod()).isEqualTo(RequestMethod.GET);
    assertThat(request.getUrl()).isEqualTo("/v2/cases/42");
    assertThat(request.getBodyAsString()).isEmpty();
    assertThat(result.getCaseKey()).isEqualTo(42L);
    assertThat(result.getProcessInstanceKey()).isEqualTo(24L);
    assertThat(result.getProcessDefinitionId()).isEqualTo("loan");
    assertThat(result.getTenantId()).isEqualTo("lending");
    assertThat(result.getBusinessId()).isEqualTo("LA-1");
    assertThat(result.getTitle()).isEqualTo("Loan application");
    assertThat(result.getState()).isEqualTo(CaseState.ACTIVE);
    assertThat(result.getStages())
        .singleElement()
        .satisfies(
            stage -> {
              assertThat(stage.getElementId()).isEqualTo("review");
              assertThat(stage.getName()).isEqualTo("Review");
              assertThat(stage.isStart()).isTrue();
              assertThat(stage.isAlternative()).isFalse();
              assertThat(stage.getState()).isEqualTo(CaseStageState.ACTIVE);
              assertThat(stage.getNextStageIds()).containsExactly("decision");
            });
  }

  @Test
  void shouldHonorRequestTimeout(final WireMockRuntimeInfo mockInfo) {
    // given
    mockInfo.getWireMock().register(get("/v2/cases/42").willReturn(ok().withFixedDelay(3_000)));

    // when / then
    assertThatThrownBy(
            () -> client.newCaseGetRequest(42L).requestTimeout(Duration.ofMillis(100)).execute())
        .hasRootCauseInstanceOf(SocketTimeoutException.class);
  }

  @ParameterizedTest
  @ValueSource(longs = {0, -1})
  void shouldRejectNonPositiveCaseKey(final long caseKey) {
    // when / then
    assertThatIllegalArgumentException()
        .isThrownBy(() -> client.newCaseGetRequest(caseKey))
        .withMessage("caseKey must be greater than 0");
  }
}
