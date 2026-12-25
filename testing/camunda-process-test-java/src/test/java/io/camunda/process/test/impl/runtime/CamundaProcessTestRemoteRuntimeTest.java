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
package io.camunda.process.test.impl.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.CamundaClientBuilder;
import io.camunda.client.CamundaClientConfiguration;
import io.camunda.client.api.command.ClientException;
import io.camunda.client.api.response.BrokerInfo;
import io.camunda.client.api.response.PartitionBrokerHealth;
import io.camunda.client.api.response.PartitionInfo;
import io.camunda.client.api.response.Topology;
import io.camunda.process.test.api.CamundaClientBuilderFactory;
import io.camunda.process.test.api.CamundaProcessTestRuntimeMode;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class CamundaProcessTestRemoteRuntimeTest {

  @Mock private CamundaClientBuilder camundaClientBuilder;

  @Mock(answer = Answers.RETURNS_DEEP_STUBS)
  private CamundaClient camundaClient;

  @Mock private Topology topology;

  @Test
  void shouldCreateRuntime() {
    // given/when
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .build();

    // then
    assertThat(camundaRuntime).isInstanceOf(CamundaProcessTestRemoteRuntime.class);
  }

  @Test
  void shouldCreateRuntimeWithDefaults() {
    // given
    final CamundaProcessTestRuntimeBuilderImpl builder =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE);

    // when
    final CamundaProcessTestRuntime camundaRuntime = builder.build();

    // then
    assertThat(camundaRuntime.getCamundaRestApiAddress())
        .hasHost("0.0.0.0")
        .hasPort(ContainerRuntimePorts.CAMUNDA_REST_API);

    assertThat(camundaRuntime.getCamundaGrpcApiAddress())
        .hasHost("0.0.0.0")
        .hasPort(ContainerRuntimePorts.CAMUNDA_GATEWAY_API);

    assertThat(camundaRuntime.getCamundaMonitoringApiAddress())
        .hasHost("0.0.0.0")
        .hasPort(ContainerRuntimePorts.CAMUNDA_MONITORING_API);

    assertThat(camundaRuntime.getConnectorsRestApiAddress()).hasHost("0.0.0.0").hasPort(8086);

    assertThat(builder.getRemoteRuntimeConnectionTimeout())
        .isEqualTo(CamundaProcessTestRuntimeDefaults.DEFAULT_REMOTE_RUNTIME_CONNECTION_TIMEOUT);
  }

  @Test
  void shouldConfigureRuntime() {
    // given
    final URI remoteCamundaMonitoringApiAddress = URI.create("http://camunda.com:1000");
    final URI remoteConnectorsRestApiAddress = URI.create("http://camunda.com:2000");

    // when
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withRemoteCamundaMonitoringApiAddress(remoteCamundaMonitoringApiAddress)
            .withRemoteConnectorsRestApiAddress(remoteConnectorsRestApiAddress)
            .build();

    // then
    assertThat(camundaRuntime.getCamundaMonitoringApiAddress())
        .isEqualTo(remoteCamundaMonitoringApiAddress);

    assertThat(camundaRuntime.getConnectorsRestApiAddress())
        .isEqualTo(remoteConnectorsRestApiAddress);
  }

  @Test
  void shouldConfigureRuntimeWithClientBuilder() {
    // given
    final URI camundaRestApiAddress = URI.create("http://camunda.com:1000");
    final URI camundaGrpcApiAddress = URI.create("http://camunda.com:2000");

    final CamundaClientBuilderFactory clientBuilderFactory =
        () ->
            CamundaClient.newClientBuilder()
                .restAddress(camundaRestApiAddress)
                .grpcAddress(camundaGrpcApiAddress);

    // when
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(clientBuilderFactory)
            .build();

    // then
    assertThat(camundaRuntime.getCamundaRestApiAddress()).isEqualTo(camundaRestApiAddress);
    assertThat(camundaRuntime.getCamundaGrpcApiAddress()).isEqualTo(camundaGrpcApiAddress);
  }

  @Test
  void shouldNotUsePhysicalTenantByDefault() {
    // given/when
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .build();

    // then
    assertThat(camundaRuntime.getPhysicalTenantId()).isEmpty();
    assertThat(getClientPhysicalTenantId(camundaRuntime)).isNull();
  }

  @Test
  void shouldSetPhysicalTenantOnClient() {
    // given/when
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withRemotePhysicalTenantId("moonmission")
            .build();

    // then
    assertThat(camundaRuntime.getPhysicalTenantId()).contains("moonmission");
    assertThat(getClientPhysicalTenantId(camundaRuntime)).isEqualTo("moonmission");
  }

  @Test
  void shouldSetPhysicalTenantOnClientWithClientOverrides() {
    // given
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderOverrides(
                builder -> builder.defaultRequestTimeout(Duration.ofSeconds(5)))
            .withRemotePhysicalTenantId("moonmission")
            .build();

    // when
    final CamundaClientConfiguration configuration = getClientConfiguration(camundaRuntime);

    // then
    assertThat(configuration.getPhysicalTenantId()).contains("moonmission");
    assertThat(configuration.getDefaultRequestTimeout()).isEqualTo(Duration.ofSeconds(5));
  }

  @Test
  void shouldAcceptSamePhysicalTenantOnClient() {
    // given
    final CamundaClientBuilderFactory clientBuilderFactory =
        () -> CamundaClient.newClientBuilder().physicalTenantId("moonmission");

    // when
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(clientBuilderFactory)
            .withRemotePhysicalTenantId("moonmission")
            .build();

    // then
    assertThat(camundaRuntime.getPhysicalTenantId()).contains("moonmission");
    assertThat(getClientPhysicalTenantId(camundaRuntime)).isEqualTo("moonmission");
  }

  @Test
  void shouldFailIfPhysicalTenantDiffersFromClient() {
    // given
    final CamundaClientBuilderFactory clientBuilderFactory =
        () -> CamundaClient.newClientBuilder().physicalTenantId("clienttenant");

    final CamundaProcessTestRuntimeBuilderImpl builder =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(clientBuilderFactory)
            .withRemotePhysicalTenantId("remotetenant");

    // when/then
    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("remotetenant")
        .hasMessageContaining("clienttenant");
  }

  @Test
  void shouldBuildOneClientToReadTheClientConfiguration() {
    // given
    final AtomicInteger builtClients = new AtomicInteger();
    final CamundaClientBuilderFactory clientBuilderFactory =
        () -> {
          builtClients.incrementAndGet();
          return CamundaClient.newClientBuilder();
        };

    final CamundaProcessTestRuntimeBuilderImpl builder =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(clientBuilderFactory)
            .withRemotePhysicalTenantId("remotetenant");

    // when
    builder.build();

    // then the client is built once for the physical tenant check and the addresses
    assertThat(builtClients).hasValue(1);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " "})
  void shouldFailIfClientPhysicalTenantIsBlank(final String clientPhysicalTenantId) {
    // given a blank physical tenant of the client, e.g. from an empty environment variable. The
    // client applies it again when it is built, so it would not use the physical tenant of the
    // runtime.
    final CamundaClientBuilderFactory clientBuilderFactory =
        () -> CamundaClient.newClientBuilder().physicalTenantId(clientPhysicalTenantId);

    final CamundaProcessTestRuntimeBuilderImpl builder =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(clientBuilderFactory)
            .withRemotePhysicalTenantId("remotetenant");

    // when/then
    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("'remotetenant'")
        .hasMessageContaining("'" + clientPhysicalTenantId + "'");
  }

  @Test
  void shouldKeepClientPhysicalTenantIfRemotePhysicalTenantIsNotSet() {
    // given
    final CamundaClientBuilderFactory clientBuilderFactory =
        () -> CamundaClient.newClientBuilder().physicalTenantId("clienttenant");

    // when
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(clientBuilderFactory)
            .build();

    // then the purge is not scoped to the physical tenant of the client
    assertThat(camundaRuntime.getPhysicalTenantId()).isEmpty();
    assertThat(getClientPhysicalTenantId(camundaRuntime)).isEqualTo("clienttenant");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "  "})
  void shouldRejectBlankPhysicalTenantId(final String physicalTenantId) {
    // given a blank ID, which must not be mistaken for an unset one. That would purge the whole
    // cluster instead of the physical tenant.
    final CamundaProcessTestRuntimeBuilderImpl builder =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withRemotePhysicalTenantId(physicalTenantId);

    // when/then
    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Invalid physical tenant ID")
        .hasMessageContaining("[a-z0-9]+");
  }

  @ParameterizedTest
  @ValueSource(strings = {"default", "cpt", "moonmission2", "0123", "a", "tenantid"})
  void shouldAcceptValidPhysicalTenantId(final String physicalTenantId) {
    // given/when
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withRemotePhysicalTenantId(physicalTenantId)
            .build();

    // then
    assertThat(camundaRuntime.getPhysicalTenantId()).contains(physicalTenantId);
  }

  @Test
  void shouldAcceptPhysicalTenantIdWithMaxLength() {
    // given
    final String physicalTenantId = tenantId(64);

    // when
    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withRemotePhysicalTenantId(physicalTenantId)
            .build();

    // then
    assertThat(camundaRuntime.getPhysicalTenantId()).contains(physicalTenantId);
  }

  @ParameterizedTest
  @ValueSource(strings = {"moon-mission-test", "Cpt", "cpt_1", "cpt.1", "cpt/1", "tenant id", "ä"})
  void shouldRejectInvalidPhysicalTenantId(final String physicalTenantId) {
    // given
    final CamundaProcessTestRuntimeBuilderImpl builder =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withRemotePhysicalTenantId(physicalTenantId);

    // when/then
    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("'" + physicalTenantId + "'")
        .hasMessageContaining("[a-z0-9]+")
        .hasMessageContaining("64");
  }

  @Test
  void shouldRejectPhysicalTenantIdLongerThanMaxLength() {
    // given
    final CamundaProcessTestRuntimeBuilderImpl builder =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withRemotePhysicalTenantId(tenantId(65));

    // when/then
    assertThatThrownBy(builder::build)
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("at most 64 characters");
  }

  private static String tenantId(final int length) {
    final char[] chars = new char[length];
    Arrays.fill(chars, 'a');
    return new String(chars);
  }

  private static String getClientPhysicalTenantId(final CamundaProcessTestRuntime runtime) {
    return getClientPhysicalTenantId(runtime.getCamundaClientBuilderFactory());
  }

  private static String getClientPhysicalTenantId(final CamundaClientBuilderFactory factory) {
    try (final CamundaClient client = factory.get().build()) {
      return client.getConfiguration().getPhysicalTenantId();
    }
  }

  private static CamundaClientConfiguration getClientConfiguration(
      final CamundaProcessTestRuntime runtime) {
    try (final CamundaClient client = runtime.getCamundaClientBuilderFactory().get().build()) {
      return client.getConfiguration();
    }
  }

  @Test
  void shouldCheckConnectionOnStart() {
    // given
    when(camundaClientBuilder.build()).thenReturn(camundaClient);

    when(camundaClient.newTopologyRequest().send().join()).thenReturn(topology);

    final BrokerInfo brokerInfo = mock(BrokerInfo.class);
    final PartitionInfo partitionInfo = mock(PartitionInfo.class);
    when(brokerInfo.getPartitions()).thenReturn(Collections.singletonList(partitionInfo));
    when(partitionInfo.getHealth()).thenReturn(PartitionBrokerHealth.HEALTHY);

    when(topology.getBrokers()).thenReturn(Collections.singletonList(brokerInfo));
    when(topology.getGatewayVersion()).thenReturn("testing");

    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(() -> camundaClientBuilder)
            .build();

    // when/then
    assertThatNoException().isThrownBy(camundaRuntime::start);

    // note: 2 times = 1 for stubbing + 1 for the remote runtime
    verify(camundaClient, times(2)).newTopologyRequest();
  }

  @Test
  void shouldFailOnStartIfConnectionFails() {
    // given
    when(camundaClientBuilder.build()).thenReturn(camundaClient);

    when(camundaClient.newTopologyRequest().send().join())
        .thenThrow(new ClientException("expected"));

    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(() -> camundaClientBuilder)
            .withRemoteRuntimeConnectionTimeout(Duration.ofSeconds(1))
            .build();

    // when/then
    assertThatThrownBy(camundaRuntime::start)
        .hasMessage("Failed to connect to remote Camunda runtime.");
  }

  @Test
  void shouldFailOnStartIfTheRuntimeIsUnhealthy() {
    // given
    when(camundaClientBuilder.build()).thenReturn(camundaClient);

    when(camundaClient.newTopologyRequest().send().join()).thenReturn(topology);

    final BrokerInfo brokerInfo = mock(BrokerInfo.class);

    final PartitionInfo healthyPartition = mock(PartitionInfo.class);
    when(healthyPartition.getHealth()).thenReturn(PartitionBrokerHealth.HEALTHY);

    final PartitionInfo unhealthyPartition = mock(PartitionInfo.class);
    when(unhealthyPartition.getHealth()).thenReturn(PartitionBrokerHealth.UNHEALTHY);

    when(brokerInfo.getPartitions())
        .thenReturn(Arrays.asList(healthyPartition, unhealthyPartition));

    when(topology.getBrokers()).thenReturn(Collections.singletonList(brokerInfo));

    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(() -> camundaClientBuilder)
            .withRemoteRuntimeConnectionTimeout(Duration.ofSeconds(1))
            .build();

    // when/then
    assertThatThrownBy(camundaRuntime::start)
        .hasMessage("Failed to connect to remote Camunda runtime.")
        .cause()
        .hasMessageContaining("Cluster is unhealthy. [topology:");
  }

  @Test
  void shouldFailOnStartIfNoPartitionsAreAvailable() {
    // given
    when(camundaClientBuilder.build()).thenReturn(camundaClient);

    when(camundaClient.newTopologyRequest().send().join()).thenReturn(topology);

    final BrokerInfo brokerInfo = mock(BrokerInfo.class);
    when(brokerInfo.getPartitions()).thenReturn(Collections.emptyList());

    when(topology.getBrokers()).thenReturn(Collections.singletonList(brokerInfo));

    final CamundaProcessTestRuntime camundaRuntime =
        CamundaProcessTestContainerRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(() -> camundaClientBuilder)
            .withRemoteRuntimeConnectionTimeout(Duration.ofSeconds(1))
            .build();

    // when/then
    assertThatThrownBy(camundaRuntime::start)
        .hasMessage("Failed to connect to remote Camunda runtime.")
        .cause()
        .hasMessageContaining(
            "Cluster has no available partitions. Please check the runtime logs for errors. [topology:");
  }
}
