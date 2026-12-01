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

import io.camunda.client.CamundaClientBuilder;
import io.camunda.client.CredentialsProvider;
import io.camunda.process.test.api.CamundaClientBuilderFactory;
import io.camunda.process.test.api.CamundaProcessTestRuntimeMode;
import io.camunda.process.test.api.runtime.CamundaProcessTestContainerProvider;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntimeBuilder;
import io.camunda.process.test.impl.cleanup.CleanupStrategyFactory;
import io.camunda.process.test.impl.cleanup.DefaultCleanupStrategyFactory;
import io.camunda.process.test.impl.containers.CamundaContainer.MultiTenancyConfiguration;
import io.camunda.process.test.impl.containers.ContainerFactory;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.ServiceLoader;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CamundaProcessTestRuntimeBuilderImpl implements CamundaProcessTestRuntimeBuilder {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(CamundaProcessTestRuntimeBuilderImpl.class);

  private ContainerFactory containerFactory = new ContainerFactory();

  private CleanupStrategyFactory cleanupStrategyFactory = new DefaultCleanupStrategyFactory();

  private String camundaDockerImageName =
      CamundaProcessTestRuntimeDefaults.CAMUNDA_DOCKER_IMAGE_NAME;
  private String camundaDockerImageVersion =
      CamundaProcessTestRuntimeDefaults.CAMUNDA_DOCKER_IMAGE_VERSION;

  private String elasticsearchDockerImageName =
      CamundaProcessTestRuntimeDefaults.DEFAULT_ELASTICSEARCH_DOCKER_IMAGE_NAME;
  private String elasticsearchDockerImageVersion =
      CamundaProcessTestRuntimeDefaults.ELASTICSEARCH_DOCKER_IMAGE_VERSION;

  private String connectorsDockerImageName =
      CamundaProcessTestRuntimeDefaults.CONNECTORS_DOCKER_IMAGE_NAME;
  private String connectorsDockerImageVersion =
      CamundaProcessTestRuntimeDefaults.CONNECTORS_DOCKER_IMAGE_VERSION;

  private final Map<String, String> camundaEnvVars =
      new HashMap<>(CamundaProcessTestRuntimeDefaults.CAMUNDA_ENV_VARS);
  private final Map<String, String> connectorsEnvVars =
      new HashMap<>(CamundaProcessTestRuntimeDefaults.CONNECTORS_ENV_VARS);
  private final Map<String, String> elasticsearchEnvVars = new HashMap<>();

  private final List<Integer> camundaExposedPorts =
      new ArrayList<>(CamundaProcessTestRuntimeDefaults.CAMUNDA_EXPOSED_PORTS);
  private final List<Integer> elasticsearchExposedPorts = new ArrayList<>();
  private final List<Integer> connectorsExposedPorts =
      new ArrayList<>(CamundaProcessTestRuntimeDefaults.CONNECTORS_EXPOSED_PORTS);

  private String camundaLoggerName = CamundaProcessTestRuntimeDefaults.CAMUNDA_LOGGER_NAME;
  private String elasticsearchLoggerName =
      CamundaProcessTestRuntimeDefaults.DEFAULT_ELASTICSEARCH_LOGGER_NAME;
  private String connectorsLoggerName = CamundaProcessTestRuntimeDefaults.CONNECTORS_LOGGER_NAME;

  private boolean connectorsEnabled = CamundaProcessTestRuntimeDefaults.CONNECTORS_ENABLED;
  private boolean managedScriptsEnabled = CamundaProcessTestRuntimeDefaults.MANAGED_SCRIPTS_ENABLED;
  private String managedScriptsPythonVersion =
      CamundaProcessTestRuntimeDefaults.MANAGED_SCRIPTS_PYTHON_VERSION;
  private String managedScriptsNodeVersion =
      CamundaProcessTestRuntimeDefaults.MANAGED_SCRIPTS_NODE_VERSION;
  private final Map<String, String> connectorsSecrets =
      new HashMap<>(CamundaProcessTestRuntimeDefaults.CONNECTORS_SECRETS);

  private final Map<String, String> clusterSecrets =
      new HashMap<>(CamundaProcessTestRuntimeDefaults.CLUSTER_SECRETS);

  private final List<CamundaProcessTestContainerProvider> containerProviders = new ArrayList<>();
  private boolean containerProvidersServiceLoaderEnabled = true;

  private CamundaProcessTestRuntimeMode runtimeMode =
      CamundaProcessTestRuntimeDefaults.RUNTIME_MODE;

  private URI remoteCamundaMonitoringApiAddress =
      CamundaProcessTestRuntimeDefaults.REMOTE_CAMUNDA_MONITORING_API_ADDRESS;
  private URI remoteConnectorsRestApiAddress =
      CamundaProcessTestRuntimeDefaults.REMOTE_CONNECTORS_REST_API_ADDRESS;

  private Duration remoteRuntimeConnectionTimeout =
      CamundaProcessTestRuntimeDefaults.REMOTE_RUNTIME_CONNECTION_TIMEOUT;

  private boolean isMultiTenancyEnabled = CamundaProcessTestRuntimeDefaults.MULTI_TENANCY_ENABLED;

  private String coverageReportDirectory =
      CamundaProcessTestRuntimeDefaults.COVERAGE_REPORT_DIRECTORY;

  private List<String> coverageExcludedProcesses =
      CamundaProcessTestRuntimeDefaults.COVERAGE_EXCLUDED_PROCESSES;

  private List<String> coverageExcludedDecisions =
      CamundaProcessTestRuntimeDefaults.COVERAGE_EXCLUDED_DECISIONS;

  private CamundaClientBuilderFactory camundaClientBuilderFactory =
      CamundaProcessTestRuntimeDefaults.CAMUNDA_CLIENT_BUILDER_FACTORY;
  private Consumer<CamundaClientBuilder> camundaClientOverrides = cb -> {};

  private Optional<Duration> assertionTimeout =
      CamundaProcessTestRuntimeDefaults.ASSERTION_PROPERTIES.getAssertionTimeout();
  private Optional<Duration> assertionInterval =
      CamundaProcessTestRuntimeDefaults.ASSERTION_PROPERTIES.getAssertionInterval();

  // ============ For testing =================

  public CamundaProcessTestRuntimeBuilderImpl withContainerFactory(
      final ContainerFactory containerFactory) {
    this.containerFactory = containerFactory;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCleanupStrategyFactory(
      final CleanupStrategyFactory cleanupStrategyFactory) {
    this.cleanupStrategyFactory = cleanupStrategyFactory;
    return this;
  }

  // ============ Configuration options =================

  public CamundaProcessTestRuntimeBuilderImpl withCamundaDockerImageName(
      final String dockerImageName) {
    camundaDockerImageName = dockerImageName;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCamundaDockerImageVersion(
      final String dockerImageVersion) {
    camundaDockerImageVersion = dockerImageVersion;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withElasticsearchDockerImageName(
      final String dockerImageName) {
    elasticsearchDockerImageName = dockerImageName;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withElasticsearchDockerImageVersion(
      final String dockerImageVersion) {
    elasticsearchDockerImageVersion = dockerImageVersion;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withConnectorsDockerImageName(
      final String dockerImageName) {
    connectorsDockerImageName = dockerImageName;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withConnectorsDockerImageVersion(
      final String dockerImageVersion) {
    connectorsDockerImageVersion = dockerImageVersion;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCamundaEnv(final Map<String, String> envVars) {
    camundaEnvVars.putAll(envVars);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCamundaEnv(
      final String name, final String value) {
    camundaEnvVars.put(name, value);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withElasticsearchEnv(
      final Map<String, String> envVars) {
    elasticsearchEnvVars.putAll(envVars);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withElasticsearchEnv(
      final String name, final String value) {
    elasticsearchEnvVars.put(name, value);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withConnectorsEnv(final Map<String, String> envVars) {
    connectorsEnvVars.putAll(envVars);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withConnectorsEnv(
      final String name, final String value) {
    connectorsEnvVars.put(name, value);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCamundaExposedPort(final int port) {
    camundaExposedPorts.add(port);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withElasticsearchExposedPort(final int port) {
    elasticsearchExposedPorts.add(port);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withConnectorsExposedPort(final int port) {
    connectorsExposedPorts.add(port);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCamundaLogger(final String loggerName) {
    camundaLoggerName = loggerName;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withElasticsearchLogger(final String loggerName) {
    elasticsearchLoggerName = loggerName;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withConnectorsLogger(final String loggerName) {
    connectorsLoggerName = loggerName;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withConnectorsEnabled(final boolean enabled) {
    connectorsEnabled = enabled;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withManagedScriptsEnabled(final boolean enabled) {
    managedScriptsEnabled = enabled;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withManagedScriptsPythonVersion(
      final String version) {
    managedScriptsPythonVersion = version;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withManagedScriptsNodeVersion(final String version) {
    managedScriptsNodeVersion = version;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withConnectorsSecret(
      final String name, final String value) {
    connectorsSecrets.put(name, value);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withConnectorsSecrets(
      final Map<String, String> secrets) {
    connectorsSecrets.putAll(secrets);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withClusterSecret(
      final String name, final String value) {
    clusterSecrets.put(name, value);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withClusterSecrets(
      final Map<String, String> secrets) {
    clusterSecrets.putAll(secrets);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withRuntimeMode(
      final CamundaProcessTestRuntimeMode runtimeMode) {
    this.runtimeMode = runtimeMode;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withRemoteCamundaMonitoringApiAddress(
      final URI remoteCamundaMonitoringApiAddress) {
    this.remoteCamundaMonitoringApiAddress = remoteCamundaMonitoringApiAddress;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withRemoteConnectorsRestApiAddress(
      final URI remoteConnectorsRestApiAddress) {
    this.remoteConnectorsRestApiAddress = remoteConnectorsRestApiAddress;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withRemoteRuntimeConnectionTimeout(
      final Duration remoteRuntimeConnectionTimeout) {
    this.remoteRuntimeConnectionTimeout = remoteRuntimeConnectionTimeout;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withMultiTenancyEnabled(final boolean enabled) {
    isMultiTenancyEnabled = enabled;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCamundaClientBuilderFactory(
      final CamundaClientBuilderFactory clientFactory) {
    camundaClientBuilderFactory = clientFactory;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCamundaClientBuilderOverrides(
      final Consumer<CamundaClientBuilder> clientOverridesFn) {
    camundaClientOverrides = clientOverridesFn;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCoverageReportDirectory(
      final String coverageReportDirectory) {
    this.coverageReportDirectory = coverageReportDirectory;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCoverageExcludedProcesses(
      final List<String> coverageExcludedProcesses) {
    this.coverageExcludedProcesses = coverageExcludedProcesses;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withCoverageExcludedDecisions(
      final List<String> coverageExcludedDecisions) {
    this.coverageExcludedDecisions = coverageExcludedDecisions;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withContainerProvider(
      final CamundaProcessTestContainerProvider containerProvider) {
    containerProviders.add(containerProvider);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withContainerProvidersServiceLoaderEnabled(
      final boolean enabled) {
    containerProvidersServiceLoaderEnabled = enabled;
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withAssertionTimeout(
      final Duration assertionTimeout) {
    this.assertionTimeout = Optional.ofNullable(assertionTimeout);
    return this;
  }

  public CamundaProcessTestRuntimeBuilderImpl withAssertionInterval(
      final Duration assertionInterval) {
    this.assertionInterval = Optional.ofNullable(assertionInterval);
    return this;
  }

  // ============ Build =================

  private void loadContainerProvidersFromServiceLoader() {
    if (containerProvidersServiceLoaderEnabled
        && runtimeMode != CamundaProcessTestRuntimeMode.REMOTE) {
      ServiceLoader.load(CamundaProcessTestContainerProvider.class)
          .forEach(
              containerProvider -> {
                LOGGER.debug(
                    "Loaded container provider from service loader: {}",
                    containerProvider.getClass().getName());

                containerProviders.add(containerProvider);
              });
    }
  }

  public CamundaProcessTestRuntime build() {
    loadContainerProvidersFromServiceLoader();

    switch (runtimeMode) {
      case MANAGED:
        return new CamundaProcessTestContainerRuntime(this, containerFactory);
      case REMOTE:
        if (managedScriptsEnabled) {
          LOGGER.warn(
              "Managed scripts are enabled but the runtime mode is REMOTE: the remote Connectors"
                  + " runtime must be configured to run managed scripts.");
        }
        return new CamundaProcessTestRemoteRuntime(this);
      case SHARED:
        return new CamundaProcessTestSharedRuntime(
            () -> new CamundaProcessTestContainerRuntime(this, containerFactory));
      default:
        LOGGER.warn("Unknown runtime mode: {}. Fall back to MANAGED runtime mode.", runtimeMode);
        return new CamundaProcessTestContainerRuntime(this, containerFactory);
    }
  }

  // ============ Getters =================

  public String getCamundaDockerImageName() {
    return camundaDockerImageName;
  }

  public String getCamundaDockerImageVersion() {
    return camundaDockerImageVersion;
  }

  public String getElasticsearchDockerImageName() {
    return elasticsearchDockerImageName;
  }

  public String getElasticsearchDockerImageVersion() {
    return elasticsearchDockerImageVersion;
  }

  public String getConnectorsDockerImageName() {
    return connectorsDockerImageName;
  }

  public String getConnectorsDockerImageVersion() {
    return connectorsDockerImageVersion;
  }

  public Map<String, String> getCamundaEnvVars() {
    return camundaEnvVars;
  }

  public Map<String, String> getElasticsearchEnvVars() {
    return elasticsearchEnvVars;
  }

  public Map<String, String> getConnectorsEnvVars() {
    return connectorsEnvVars;
  }

  public List<Integer> getCamundaExposedPorts() {
    return camundaExposedPorts;
  }

  public List<Integer> getElasticsearchExposedPorts() {
    return elasticsearchExposedPorts;
  }

  public List<Integer> getConnectorsExposedPorts() {
    return connectorsExposedPorts;
  }

  public String getCamundaLoggerName() {
    return camundaLoggerName;
  }

  public String getElasticsearchLoggerName() {
    return elasticsearchLoggerName;
  }

  public String getConnectorsLoggerName() {
    return connectorsLoggerName;
  }

  public boolean isConnectorsEnabled() {
    return connectorsEnabled;
  }

  public boolean isManagedScriptsEnabled() {
    return managedScriptsEnabled;
  }

  public String getManagedScriptsPythonVersion() {
    return managedScriptsPythonVersion;
  }

  public String getManagedScriptsNodeVersion() {
    return managedScriptsNodeVersion;
  }

  public boolean isMultiTenancyEnabled() {
    return isMultiTenancyEnabled;
  }

  public Map<String, String> getClusterSecrets() {
    return clusterSecrets;
  }

  public Map<String, String> getConnectorsSecrets() {
    return connectorsSecrets;
  }

  public CamundaProcessTestRuntimeMode getRuntimeMode() {
    return runtimeMode;
  }

  public URI getRemoteCamundaMonitoringApiAddress() {
    return remoteCamundaMonitoringApiAddress;
  }

  public URI getRemoteConnectorsRestApiAddress() {
    return remoteConnectorsRestApiAddress;
  }

  public Duration getRemoteRuntimeConnectionTimeout() {
    return remoteRuntimeConnectionTimeout;
  }

  public String getCoverageReportDirectory() {
    return coverageReportDirectory;
  }

  public List<String> getCoverageExcludedProcesses() {
    return coverageExcludedProcesses;
  }

  public List<String> getCoverageExcludedDecisions() {
    return coverageExcludedDecisions;
  }

  public CamundaClientBuilderFactory getConfiguredCamundaClientBuilderFactory() {
    return () -> {
      final CamundaClientBuilder clientBuilder = camundaClientBuilderFactory.get();

      if (isMultiTenancyEnabled && runtimeMode == CamundaProcessTestRuntimeMode.MANAGED) {
        clientBuilder.credentialsProvider(
            CredentialsProvider.newBasicAuthCredentialsProviderBuilder()
                .username(MultiTenancyConfiguration.MULTITENANCY_USER_USERNAME)
                .password(MultiTenancyConfiguration.MULTITENANCY_USER_PASSWORD)
                .build());
      }

      camundaClientOverrides.accept(clientBuilder);
      return clientBuilder;
    };
  }

  public List<CamundaProcessTestContainerProvider> getContainerProviders() {
    return containerProviders;
  }

  public boolean isContainerProvidersServiceLoaderEnabled() {
    return containerProvidersServiceLoaderEnabled;
  }

  public Optional<Duration> getAssertionTimeout() {
    return assertionTimeout;
  }

  public Optional<Duration> getAssertionInterval() {
    return assertionInterval;
  }

  public CleanupStrategyFactory getCleanupStrategyFactory() {
    return cleanupStrategyFactory;
  }
}
