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
package io.camunda.client;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import io.camunda.client.impl.CamundaClientBuilderImpl;
import io.camunda.client.impl.util.VersionUtil;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@WireMockTest
class ClientRestUserAgentTest {

  private static final String DEFAULT_AGENT = "camunda-client-java/" + VersionUtil.getVersion();

  @Test
  void shouldSendDefaultUserAgent(final WireMockRuntimeInfo mockInfo) {
    assertSentUserAgent(mockInfo, CamundaClient.newClientBuilder(), DEFAULT_AGENT);
  }

  @Test
  void shouldAppendTokensInOrderIgnoringNullAndBlank(final WireMockRuntimeInfo mockInfo) {
    // given
    final CamundaClientBuilder builder =
        CamundaClient.newClientBuilder()
            .appendUserAgent(" my-worker/2.0 ")
            .appendUserAgent(null)
            .appendUserAgent("  ")
            .appendUserAgent("plugin/1.0 (Linux)");

    // when / then
    assertSentUserAgent(mockInfo, builder, DEFAULT_AGENT + " my-worker/2.0 plugin/1.0 (Linux)");
  }

  @Test
  void shouldKeepAppendedTokensWhenApplyingConfiguration(final WireMockRuntimeInfo mockInfo) {
    // given
    final CamundaClientBuilderImpl configuration = new CamundaClientBuilderImpl();
    configuration.appendUserAgent("base/1.0");
    final CamundaClientBuilder builder =
        CamundaClient.newClientBuilder()
            .appendUserAgent("my-worker/2.0")
            .withConfiguration(configuration);

    // when / then
    assertSentUserAgent(mockInfo, builder, DEFAULT_AGENT + " base/1.0 my-worker/2.0");
  }

  @Test
  void shouldAppendToDefaultWhenConfigurationDoesNotOverrideUserAgent(
      final WireMockRuntimeInfo mockInfo) {
    // given
    final CamundaClientConfiguration configuration =
        mock(CamundaClientConfiguration.class, delegatesTo(new CamundaClientBuilderImpl()));
    doCallRealMethod().when(configuration).getUserAgent();
    final CamundaClientBuilder builder =
        CamundaClient.newClientBuilder()
            .withConfiguration(configuration)
            .appendUserAgent("my-worker/2.0");

    // when / then
    assertSentUserAgent(mockInfo, builder, DEFAULT_AGENT + " my-worker/2.0");
  }

  @ParameterizedTest
  @CsvSource({"my-worker/2.0, ' my-worker/2.0'", "'', ''", ", ''"})
  void shouldKeepJavaClientTokenWhenConfigurationOmitsIt(
      final String configuredUserAgent,
      final String expectedSuffix,
      final WireMockRuntimeInfo mockInfo) {
    // given
    final CamundaClientBuilderImpl base = new CamundaClientBuilderImpl();
    base.preferRestOverGrpc(true).restAddress(URI.create(mockInfo.getHttpBaseUrl()));
    final CamundaClientConfiguration configuration =
        mock(CamundaClientConfiguration.class, delegatesTo(base));
    doReturn(configuredUserAgent).when(configuration).getUserAgent();
    mockInfo.getWireMock().register(WireMock.get("/v2/topology").willReturn(okJson("{}")));

    // when
    try (final CamundaClient client = CamundaClient.newClient(configuration)) {
      client.newTopologyRequest().send().join();
    }

    // then
    mockInfo
        .getWireMock()
        .verifyThat(
            getRequestedFor(urlEqualTo("/v2/topology"))
                .withHeader("User-Agent", equalTo(DEFAULT_AGENT + expectedSuffix)));
  }

  @Test
  void shouldAppendTokenWithCloudBuilder(final WireMockRuntimeInfo mockInfo) {
    // given
    final CamundaClientBuilder builder =
        CamundaClient.newCloudClientBuilder()
            .withClusterId("cluster")
            .withClientId("client")
            .withClientSecret("secret")
            .credentialsProvider(
                CredentialsProvider.newBasicAuthCredentialsProviderBuilder()
                    .username("user")
                    .password("password")
                    .build())
            .appendUserAgent("my-worker/2.0");

    // when / then
    assertSentUserAgent(mockInfo, builder, DEFAULT_AGENT + " my-worker/2.0");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"app/1.0\r\nX-Injected: bad", "app/1.0\n", "app\u007F/1.0", "\0", "my-wörker/1.0"})
  void shouldRejectControlAndNonAsciiCharacters(final String invalidToken) {
    assertThatThrownBy(() -> CamundaClient.newClientBuilder().appendUserAgent(invalidToken))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("printable ASCII");
  }

  private static void assertSentUserAgent(
      final WireMockRuntimeInfo mockInfo,
      final CamundaClientBuilder builder,
      final String expectedUserAgent) {
    mockInfo.getWireMock().register(WireMock.get("/v2/topology").willReturn(okJson("{}")));

    try (final CamundaClient client =
        builder
            .preferRestOverGrpc(true)
            .restAddress(URI.create(mockInfo.getHttpBaseUrl()))
            .build()) {
      client.newTopologyRequest().send().join();
    }

    mockInfo
        .getWireMock()
        .verifyThat(
            getRequestedFor(urlEqualTo("/v2/topology"))
                .withHeader("User-Agent", equalTo(expectedUserAgent)));
  }
}
