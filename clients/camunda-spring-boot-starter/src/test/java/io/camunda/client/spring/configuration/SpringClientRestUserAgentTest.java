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
package io.camunda.client.spring.configuration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import io.camunda.client.CamundaClient;
import io.camunda.client.impl.CamundaObjectMapper;
import io.camunda.client.impl.NoopCredentialsProvider;
import io.camunda.client.impl.util.VersionUtil;
import io.camunda.client.jobhandling.CamundaClientExecutorService;
import io.camunda.client.spring.properties.CamundaClientProperties;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.api.Test;

@WireMockTest
class SpringClientRestUserAgentTest {

  private static final String SPRING_DEFAULT_AGENT =
      "camunda-spring-sdk/"
          + VersionUtil.getVersion()
          + " camunda-client-java/"
          + VersionUtil.getVersion();

  @Test
  void shouldSendSpringSdkBeforeJavaClientAndAppendedTokens(final WireMockRuntimeInfo mockInfo) {
    // given
    stubTopology(mockInfo);
    final var properties = new CamundaClientProperties();
    properties.setRestAddress(URI.create(mockInfo.getHttpBaseUrl()));
    properties.setPreferRestOverGrpc(true);
    final var configuration = createConfiguration(properties);

    // when
    try (final var client =
        CamundaClient.newClientBuilder()
            .withConfiguration(configuration)
            .applyEnvironmentVariableOverrides(false)
            .appendUserAgent("my-worker/2.0")
            .build()) {
      client.newTopologyRequest().send().join();
    }

    // then
    mockInfo
        .getWireMock()
        .verifyThat(
            getRequestedFor(urlEqualTo("/v2/topology"))
                .withHeader("User-Agent", equalTo(SPRING_DEFAULT_AGENT + " my-worker/2.0")));
  }

  private static SpringCamundaClientConfiguration createConfiguration(
      final CamundaClientProperties properties) {
    return new SpringCamundaClientConfiguration(
        properties,
        new CamundaObjectMapper(),
        List.of(),
        List.of(),
        CamundaClientExecutorService.createDefault(),
        new NoopCredentialsProvider(),
        context -> null);
  }

  private static void stubTopology(final WireMockRuntimeInfo mockInfo) {
    mockInfo.getWireMock().register(WireMock.get("/v2/topology").willReturn(WireMock.okJson("{}")));
  }
}
