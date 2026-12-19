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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.CamundaClientBuilder;
import io.camunda.client.impl.CamundaClientBuilderImpl;
import io.camunda.process.test.api.CamundaProcessTestRuntimeMode;
import io.camunda.process.test.api.runtime.CamundaProcessTestContainerProvider;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntimeBuilder;
import java.net.URI;
import java.time.Duration;
import java.util.Collections;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Answers;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.testcontainers.containers.GenericContainer;

@ExtendWith(MockitoExtension.class)
public class CamundaProcessTestRuntimeBuilderImplTest {

  private CamundaProcessTestRuntimeBuilderImpl runtimeBuilder;

  @Spy private CamundaClientBuilder clientBuilder = CamundaClient.newClientBuilder();

  @Mock private CamundaProcessTestContainerProvider containerProvider;

  @SuppressWarnings("rawtypes")
  @Mock(answer = Answers.RETURNS_SELF)
  private GenericContainer customContainer;

  @BeforeEach
  public void setup() {
    runtimeBuilder =
        new CamundaProcessTestRuntimeBuilderImpl()
            .withCamundaClientBuilderFactory(() -> clientBuilder);
  }

  @Test
  void shouldOverrideCamundaClientBuilderConfiguration() {
    // given
    final String tenantId = "customTenant";
    final Duration requestTimeout = Duration.ofHours(1);

    runtimeBuilder.withCamundaClientBuilderOverrides(
        clientBuilder -> {
          clientBuilder.defaultRequestTimeout(requestTimeout).defaultTenantId(tenantId);
        });

    // when
    final CamundaClientBuilderImpl client =
        (CamundaClientBuilderImpl) runtimeBuilder.getConfiguredCamundaClientBuilderFactory().get();

    // then
    verify(clientBuilder).defaultRequestTimeout(requestTimeout);
    verify(clientBuilder).defaultTenantId(tenantId);

    assertThat(client.getDefaultRequestTimeout()).isEqualTo(requestTimeout);
    assertThat(client.getDefaultTenantId()).isEqualTo(tenantId);
  }

  @Test
  void shouldConfigureAllOptionsOfPublicBuilder() {
    // given
    final CamundaProcessTestRuntimeBuilder builder = new CamundaProcessTestRuntimeBuilderImpl();
    final URI monitoringAddress = URI.create("http://camunda.example:9600");
    final URI connectorsAddress = URI.create("http://connectors.example:8085");
    final Duration connectionTimeout = Duration.ofSeconds(5);

    // when
    builder
        .withCamundaDockerImageName("my/camunda")
        .withCamundaDockerImageVersion("1.2.3")
        .withCamundaEnv("CAMUNDA_A", "a")
        .withCamundaEnv(Collections.singletonMap("CAMUNDA_B", "b"))
        .withCamundaExposedPort(1111)
        .withCamundaLogger("camunda-logger")
        .withConnectorsEnabled(true)
        .withConnectorsDockerImageName("my/connectors")
        .withConnectorsDockerImageVersion("4.5.6")
        .withConnectorsEnv("CONNECTORS_A", "a")
        .withConnectorsEnv(Collections.singletonMap("CONNECTORS_B", "b"))
        .withConnectorsExposedPort(2222)
        .withConnectorsSecret("connectors-secret-a", "a")
        .withConnectorsSecrets(Collections.singletonMap("connectors-secret-b", "b"))
        .withConnectorsLogger("connectors-logger")
        .withManagedScriptsEnabled(true)
        .withManagedScriptsPythonVersion("3.13")
        .withManagedScriptsNodeVersion("22")
        .withClusterSecret("cluster-secret-a", "a")
        .withClusterSecrets(Collections.singletonMap("cluster-secret-b", "b"))
        .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
        .withRemoteCamundaMonitoringApiAddress(monitoringAddress)
        .withRemoteConnectorsRestApiAddress(connectorsAddress)
        .withRemoteRuntimeConnectionTimeout(connectionTimeout)
        .withMultiTenancyEnabled(true)
        .withCamundaClientBuilderFactory(() -> clientBuilder)
        .withCamundaClientBuilderOverrides(overrides -> overrides.defaultTenantId("tenant"))
        .withContainerProvider(containerProvider)
        .withContainerProvidersServiceLoaderEnabled(false);

    // then
    final CamundaProcessTestRuntimeBuilderImpl impl =
        (CamundaProcessTestRuntimeBuilderImpl) builder;

    assertThat(impl.getCamundaDockerImageName()).isEqualTo("my/camunda");
    assertThat(impl.getCamundaDockerImageVersion()).isEqualTo("1.2.3");
    assertThat(impl.getCamundaEnvVars())
        .containsEntry("CAMUNDA_A", "a")
        .containsEntry("CAMUNDA_B", "b");
    assertThat(impl.getCamundaExposedPorts()).contains(1111);
    assertThat(impl.getCamundaLoggerName()).isEqualTo("camunda-logger");

    assertThat(impl.isConnectorsEnabled()).isTrue();
    assertThat(impl.getConnectorsDockerImageName()).isEqualTo("my/connectors");
    assertThat(impl.getConnectorsDockerImageVersion()).isEqualTo("4.5.6");
    assertThat(impl.getConnectorsEnvVars())
        .containsEntry("CONNECTORS_A", "a")
        .containsEntry("CONNECTORS_B", "b");
    assertThat(impl.getConnectorsExposedPorts()).contains(2222);
    assertThat(impl.getConnectorsSecrets())
        .containsEntry("connectors-secret-a", "a")
        .containsEntry("connectors-secret-b", "b");
    assertThat(impl.getConnectorsLoggerName()).isEqualTo("connectors-logger");

    assertThat(impl.isManagedScriptsEnabled()).isTrue();
    assertThat(impl.getManagedScriptsPythonVersion()).isEqualTo("3.13");
    assertThat(impl.getManagedScriptsNodeVersion()).isEqualTo("22");

    assertThat(impl.getClusterSecrets())
        .containsEntry("cluster-secret-a", "a")
        .containsEntry("cluster-secret-b", "b");

    assertThat(impl.getRuntimeMode()).isEqualTo(CamundaProcessTestRuntimeMode.REMOTE);
    assertThat(impl.getRemoteCamundaMonitoringApiAddress()).isEqualTo(monitoringAddress);
    assertThat(impl.getRemoteConnectorsRestApiAddress()).isEqualTo(connectorsAddress);
    assertThat(impl.getRemoteRuntimeConnectionTimeout()).isEqualTo(connectionTimeout);
    assertThat(impl.isMultiTenancyEnabled()).isTrue();

    assertThat(impl.getContainerProviders()).containsExactly(containerProvider);
    assertThat(impl.isContainerProvidersServiceLoaderEnabled()).isFalse();

    // the client builder factory and its overrides
    impl.getConfiguredCamundaClientBuilderFactory().get();
    verify(clientBuilder).defaultTenantId("tenant");
  }

  @Test
  void shouldBuildRemoteRuntimeFromPublicApi() {
    // given
    final URI restAddress = URI.create("http://camunda.example:8080");
    final URI grpcAddress = URI.create("http://camunda.example:26500");
    final URI monitoringAddress = URI.create("http://camunda.example:9600");
    final URI connectorsAddress = URI.create("http://connectors.example:8085");

    // when
    final CamundaProcessTestRuntime runtime =
        CamundaProcessTestRuntime.newBuilder()
            .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
            .withCamundaClientBuilderFactory(
                () ->
                    CamundaClient.newClientBuilder()
                        .restAddress(restAddress)
                        .grpcAddress(grpcAddress))
            .withRemoteCamundaMonitoringApiAddress(monitoringAddress)
            .withRemoteConnectorsRestApiAddress(connectorsAddress)
            .withRemoteRuntimeConnectionTimeout(Duration.ofSeconds(5))
            .build();

    // then
    assertThat(runtime.getCamundaRestApiAddress()).isEqualTo(restAddress);
    assertThat(runtime.getCamundaGrpcApiAddress()).isEqualTo(grpcAddress);
    assertThat(runtime.getCamundaMonitoringApiAddress()).isEqualTo(monitoringAddress);
    assertThat(runtime.getConnectorsRestApiAddress()).isEqualTo(connectorsAddress);
  }

  @Test
  void shouldLoadContainerProvidersViaServiceLoaderByDefault() {
    // given: the DummyContainerProvider is registered in the service loader file
    runtimeBuilder.withRuntimeMode(CamundaProcessTestRuntimeMode.MANAGED);

    // when
    runtimeBuilder.build();

    // then
    assertThat(runtimeBuilder.isContainerProvidersServiceLoaderEnabled()).isTrue();

    assertThat(runtimeBuilder.getContainerProviders())
        .hasSize(1)
        .first()
        .isInstanceOf(DummyContainerProvider.class);
  }

  @ParameterizedTest
  @EnumSource(
      value = CamundaProcessTestRuntimeMode.class,
      names = {"MANAGED", "SHARED"})
  void shouldIgnoreRemotePhysicalTenant(final CamundaProcessTestRuntimeMode runtimeMode) {
    // given a physical tenant that would be a conflict for a remote runtime
    clientBuilder.physicalTenantId("clienttenant");

    runtimeBuilder.withRuntimeMode(runtimeMode).withRemotePhysicalTenantId("remotetenant");

    // when
    final CamundaProcessTestRuntime runtime = runtimeBuilder.build();

    // then the runtime has no physical tenant, and the client keeps its configuration
    assertThat(runtime.getPhysicalTenantId()).isEmpty();
    try (final CamundaClient client =
        runtimeBuilder.getConfiguredCamundaClientBuilderFactory().get().build()) {
      assertThat(client.getConfiguration().getPhysicalTenantId()).isEqualTo("clienttenant");
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = CamundaProcessTestRuntimeMode.class,
      names = {"MANAGED", "SHARED"})
  void shouldNotValidateRemotePhysicalTenant(final CamundaProcessTestRuntimeMode runtimeMode) {
    // given an ID that is invalid for a remote runtime
    runtimeBuilder.withRuntimeMode(runtimeMode).withRemotePhysicalTenantId("Not-Valid");

    // when/then
    assertThatNoException().isThrownBy(runtimeBuilder::build);
  }

  @Test
  void shouldDisableLoadContainerProvider() {
    // given
    runtimeBuilder.withContainerProvidersServiceLoaderEnabled(false);

    // when
    runtimeBuilder.build();

    // then
    assertThat(runtimeBuilder.isContainerProvidersServiceLoaderEnabled()).isFalse();
    assertThat(runtimeBuilder.getContainerProviders()).isEmpty();
  }

  @Test
  void shouldAddCustomContainersFromProviders() {
    // given
    //noinspection unchecked
    when(containerProvider.createContainer(any())).thenReturn(customContainer);

    runtimeBuilder.withContainerProvider(containerProvider);

    // when
    runtimeBuilder.build();

    // then
    assertThat(runtimeBuilder.getContainerProviders())
        .hasSize(2)
        .contains(containerProvider)
        .hasAtLeastOneElementOfType(DummyContainerProvider.class);
  }

  @Test
  void shouldLoadContainerProvidersViaServiceLoaderForSharedRuntime() {
    // given: the DummyContainerProvider is registered in the service loader file
    runtimeBuilder.withRuntimeMode(CamundaProcessTestRuntimeMode.SHARED);

    // when
    runtimeBuilder.build();

    // then
    assertThat(runtimeBuilder.isContainerProvidersServiceLoaderEnabled()).isTrue();

    assertThat(runtimeBuilder.getContainerProviders())
        .hasSize(1)
        .first()
        .isInstanceOf(DummyContainerProvider.class);
  }
}
