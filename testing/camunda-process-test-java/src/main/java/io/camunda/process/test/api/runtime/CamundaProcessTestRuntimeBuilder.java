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
package io.camunda.process.test.api.runtime;

import io.camunda.client.CamundaClientBuilder;
import io.camunda.process.test.api.CamundaClientBuilderFactory;
import io.camunda.process.test.api.CamundaProcessTestRuntimeMode;
import java.net.URI;
import java.time.Duration;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Configures and builds a {@link CamundaProcessTestRuntime}. Create a builder with {@link
 * CamundaProcessTestRuntime#newBuilder()}.
 *
 * <p>By default, the builder reads the configuration from the Camunda Process Test properties file
 * and the environment variables, like the JUnit extension. The options of the builder override it.
 */
public interface CamundaProcessTestRuntimeBuilder {

  /**
   * Configure the Camunda Docker image name of the runtime.
   *
   * @param dockerImageName the Docker image name to use
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withCamundaDockerImageName(String dockerImageName);

  /**
   * Configure the Camunda Docker image version of the runtime.
   *
   * @param dockerImageVersion the version to use
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withCamundaDockerImageVersion(String dockerImageVersion);

  /**
   * Add environment variables to the Camunda runtime.
   *
   * @param envVars environment variables to add
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withCamundaEnv(Map<String, String> envVars);

  /**
   * Add an environment variable to the Camunda runtime.
   *
   * @param name the variable name
   * @param value the variable value
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withCamundaEnv(String name, String value);

  /**
   * Add an exposed port to the Camunda runtime.
   *
   * @param port the port to add
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withCamundaExposedPort(int port);

  /**
   * Configure the name of the logger that receives the output of the Camunda runtime.
   *
   * @param loggerName the logger name
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withCamundaLogger(String loggerName);

  /**
   * Enable or disable the Connectors. By default, the Connectors are disabled.
   *
   * @param enabled set {@code true} to enable the Connectors
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withConnectorsEnabled(boolean enabled);

  /**
   * Configure the Connectors Docker image name of the runtime.
   *
   * @param dockerImageName the Docker image name to use
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withConnectorsDockerImageName(String dockerImageName);

  /**
   * Configure the Connectors Docker image version of the runtime.
   *
   * @param dockerImageVersion the version to use
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withConnectorsDockerImageVersion(String dockerImageVersion);

  /**
   * Add environment variables to the Connectors runtime.
   *
   * @param envVars environment variables to add
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withConnectorsEnv(Map<String, String> envVars);

  /**
   * Add an environment variable to the Connectors runtime.
   *
   * @param name the variable name
   * @param value the variable value
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withConnectorsEnv(String name, String value);

  /**
   * Add an exposed port to the Connectors runtime.
   *
   * @param port the port to add
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withConnectorsExposedPort(int port);

  /**
   * Add a secret to the Connectors runtime.
   *
   * @param name the name of the secret
   * @param value the value of the secret
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withConnectorsSecret(String name, String value);

  /**
   * Add secrets to the Connectors runtime.
   *
   * @param secrets the secrets to add, by name
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withConnectorsSecrets(Map<String, String> secrets);

  /**
   * Configure the name of the logger that receives the output of the Connectors runtime.
   *
   * @param loggerName the logger name
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withConnectorsLogger(String loggerName);

  /**
   * Enable or disable managed scripts. If enabled, the Connectors runtime is enabled too, and runs
   * the Python and JavaScript scripts of managed-script tasks. Managed scripts are disabled by
   * default.
   *
   * @param enabled set {@code true} to enable managed scripts
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withManagedScriptsEnabled(boolean enabled);

  /**
   * Configure the Python version that managed scripts run with, such as {@code 3.13}. By default,
   * the latest version of the package repository of the Connectors image.
   *
   * @param version the Python version, 3.10 or later
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withManagedScriptsPythonVersion(String version);

  /**
   * Configure the Node.js version that managed scripts run with. By default, the latest version of
   * the package repository of the Connectors image.
   *
   * @param version the Node.js version
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withManagedScriptsNodeVersion(String version);

  /**
   * Add a secret to the cluster's secret store. The secret can be referenced in process resources
   * as {@code =camunda.secrets.<NAME>}.
   *
   * <p>Only applies when the runtime is started by the builder. With a remote runtime, the secret
   * is ignored because the remote cluster owns its secret store.
   *
   * @param name the name of the secret
   * @param value the value of the secret
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withClusterSecret(String name, String value);

  /**
   * Add secrets to the cluster's secret store. See {@link #withClusterSecret(String, String)}.
   *
   * @param secrets the secrets to add, by name
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withClusterSecrets(Map<String, String> secrets);

  /**
   * Configure the mode of the runtime (managed/remote/shared).
   *
   * @param runtimeMode the runtime mode to use
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withRuntimeMode(CamundaProcessTestRuntimeMode runtimeMode);

  /**
   * Configure the address to the remote runtime's monitoring API.
   *
   * @param remoteCamundaMonitoringApiAddress the address of the monitoring API
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withRemoteCamundaMonitoringApiAddress(
      URI remoteCamundaMonitoringApiAddress);

  /**
   * Configure the address to the remote Connectors REST API.
   *
   * @param remoteConnectorsRestApiAddress the address of the Connectors REST API
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withRemoteConnectorsRestApiAddress(
      URI remoteConnectorsRestApiAddress);

  /**
   * Configure how long to wait for the connection to the remote runtime.
   *
   * @param remoteRuntimeConnectionTimeout the connection timeout
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withRemoteRuntimeConnectionTimeout(
      Duration remoteRuntimeConnectionTimeout);

  /**
   * Configure the physical tenant of the remote runtime to run the tests on.
   *
   * <p>The runtime configures the client with this physical tenant. This isolates the test runs
   * from the other data of the runtime, for example, the data of a local development cluster.
   *
   * <p>If the client is also configured with a physical tenant, it must be the same one. Only
   * applies to a remote runtime. Other runtimes start their own cluster and ignore it.
   *
   * <p>The ID must be lowercase alphanumeric ({@code [a-z0-9]+}) and at most 64 characters long.
   * Otherwise, building the remote runtime fails.
   *
   * @param remotePhysicalTenantId the ID of the physical tenant, or {@code null} to not use a
   *     dedicated physical tenant
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withRemotePhysicalTenantId(String remotePhysicalTenantId);

  /**
   * Enable or disable multi-tenancy in the runtime. By default, multi-tenancy is disabled.
   *
   * @param enabled set {@code true} to enable multi-tenancy
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withMultiTenancyEnabled(boolean enabled);

  /**
   * Configure the client builder factory to create the Camunda client. Use this for a full custom
   * client configuration.
   *
   * @param camundaClientBuilderFactory the factory to create the Camunda client builder
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withCamundaClientBuilderFactory(
      CamundaClientBuilderFactory camundaClientBuilderFactory);

  /**
   * Override the existing connection configuration to the Camunda runtime.
   *
   * @param camundaClientBuilderOverrides consumer that overrides the client builder's configuration
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withCamundaClientBuilderOverrides(
      Consumer<CamundaClientBuilder> camundaClientBuilderOverrides);

  /**
   * Add a custom container via the given provider to the runtime. The container will be started
   * together with the runtime and stopped when the runtime is closed.
   *
   * @param containerProvider the provider of the custom container
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withContainerProvider(
      CamundaProcessTestContainerProvider containerProvider);

  /**
   * Enable or disable the loading of custom container providers via the Java ServiceLoader. By
   * default, the ServiceLoader is enabled.
   *
   * @param enabled whether to load container providers via the Java ServiceLoader or not
   * @return this builder
   */
  CamundaProcessTestRuntimeBuilder withContainerProvidersServiceLoaderEnabled(boolean enabled);

  /**
   * Builds the runtime. The runtime is not started yet, call {@link
   * CamundaProcessTestRuntime#start()}.
   *
   * @return the runtime
   */
  CamundaProcessTestRuntime build();
}
