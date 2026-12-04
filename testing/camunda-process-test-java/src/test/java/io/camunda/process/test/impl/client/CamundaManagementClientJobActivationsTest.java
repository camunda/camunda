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
package io.camunda.process.test.impl.client;

import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.serverError;
import static com.github.tomakehurst.wiremock.client.WireMock.status;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

public class CamundaManagementClientJobActivationsTest {

  private static final String JOB_ACTIVATIONS_PATH = "/actuator/jobActivations";

  @RegisterExtension
  private static final WireMockExtension MANAGEMENT_API =
      WireMockExtension.newInstance()
          .options(WireMockConfiguration.wireMockConfig().dynamicPort())
          .build();

  private final CamundaManagementClient client =
      CamundaManagementClient.createClient(URI.create(MANAGEMENT_API.baseUrl()));

  @Test
  void shouldCancelPendingJobActivations() {
    // given
    MANAGEMENT_API.stubFor(
        delete(urlPathEqualTo(JOB_ACTIVATIONS_PATH))
            .willReturn(okJson("{\"cancelledRequests\":2}")));

    // when
    client.cancelPendingJobActivations();
    client.cancelPendingJobActivations();

    // then
    MANAGEMENT_API.verify(2, deleteRequestedFor(urlPathEqualTo(JOB_ACTIVATIONS_PATH)));
  }

  @ParameterizedTest
  @ValueSource(ints = {401, 403, 404, 405})
  void shouldSkipFurtherCancellationsIfEndpointIsNotAvailable(final int statusCode) {
    // given - e.g. an older runtime without the endpoint, or the endpoint is not enabled
    MANAGEMENT_API.stubFor(
        delete(urlPathEqualTo(JOB_ACTIVATIONS_PATH)).willReturn(status(statusCode)));

    // when
    assertThatCode(client::cancelPendingJobActivations).doesNotThrowAnyException();
    assertThatCode(client::cancelPendingJobActivations).doesNotThrowAnyException();

    // then
    MANAGEMENT_API.verify(1, deleteRequestedFor(urlPathEqualTo(JOB_ACTIVATIONS_PATH)));
  }

  @Test
  void shouldFailAndRetryOnNextInvocationIfCancellationFailed() {
    // given
    MANAGEMENT_API.stubFor(
        delete(urlPathEqualTo(JOB_ACTIVATIONS_PATH))
            .willReturn(serverError().withBody("{\"error\":\"timeout\"}")));

    // when/then
    assertThatThrownBy(client::cancelPendingJobActivations)
        .hasMessage("Request failed. [code: 500, message: {\"error\":\"timeout\"}]");
    assertThatThrownBy(client::cancelPendingJobActivations)
        .hasMessage("Request failed. [code: 500, message: {\"error\":\"timeout\"}]");
    MANAGEMENT_API.verify(2, deleteRequestedFor(urlPathEqualTo(JOB_ACTIVATIONS_PATH)));
  }

  @Test
  void shouldFailIfRuntimeIsNotReachable() {
    // given
    final CamundaManagementClient unreachableClient =
        CamundaManagementClient.createClient(URI.create("http://localhost:1"));

    // when/then
    assertThatThrownBy(unreachableClient::cancelPendingJobActivations)
        .hasMessage("Failed to cancel the pending job activation requests.");
  }
}
