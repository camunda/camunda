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

import io.camunda.client.api.response.Topology;
import io.camunda.process.test.api.CamundaClientBuilderFactory;
import io.camunda.process.test.api.runtime.CamundaProcessTestContainerContext;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.impl.containers.CamundaContainer;
import io.camunda.process.test.impl.containers.CamundaContainer.MultiTenancyConfiguration;
import io.camunda.process.test.impl.containers.ConnectorsContainer;
import io.camunda.process.test.impl.containers.ContainerFactory;
import io.camunda.process.test.impl.containers.ManagedScriptsImage;
import io.camunda.process.test.impl.runtime.logging.CamundaLogEntry;
import io.camunda.process.test.impl.runtime.logging.ConnectorsLogEntry;
import io.camunda.process.test.impl.runtime.logging.LogEntry;
import io.camunda.process.test.impl.runtime.logging.Slf4jJsonLogConsumer;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.output.Slf4jLogConsumer;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.images.ImagePullPolicy;
import org.testcontainers.images.PullPolicy;

public class CamundaProcessTestContainerRuntime
    implements AutoCloseable, CamundaProcessTestRuntime {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(CamundaProcessTestContainerRuntime.class);

  private static final String NETWORK_ALIAS_CAMUNDA = "camunda";
  private static final String NETWORK_ALIAS_ELASTICSEARCH = "elasticsearch";
  private static final String NETWORK_ALIAS_CONNECTORS = "connectors";

  private static final String ELASTICSEARCH_URL =
      "http://" + NETWORK_ALIAS_ELASTICSEARCH + ":" + ContainerRuntimePorts.ELASTICSEARCH_REST_API;

  private static final String CAMUNDA_GRPC_API =
      "http://" + NETWORK_ALIAS_CAMUNDA + ":" + ContainerRuntimePorts.CAMUNDA_GATEWAY_API;
  private static final String CAMUNDA_REST_API =
      "http://" + NETWORK_ALIAS_CAMUNDA + ":" + ContainerRuntimePorts.CAMUNDA_REST_API;

  private static final URI DISABLED_CONNECTORS_ADDRESS =
      URI.create(
          "http://"
              + NETWORK_ALIAS_CONNECTORS
              + ":"
              + ContainerRuntimePorts.CONNECTORS_REST_API
              + "/disabled");

  private final ContainerFactory containerFactory;

  private final Network network;
  private final CamundaContainer camundaContainer;
  private final ConnectorsContainer connectorsContainer;

  private final CamundaClientBuilderFactory camundaClientBuilderFactory;
  private final boolean isMultiTenancyEnabled;
  private final boolean connectorsEnabled;

  private final List<GenericContainer<?>> containers = new ArrayList<>();
  private boolean isStarted = false;

  public CamundaProcessTestContainerRuntime(
      final CamundaProcessTestRuntimeBuilderImpl builder, final ContainerFactory containerFactory) {
    this.containerFactory = containerFactory;

    camundaClientBuilderFactory = builder.getConfiguredCamundaClientBuilderFactory();
    isMultiTenancyEnabled = builder.isMultiTenancyEnabled();
    // Managed scripts run in the Connectors runtime.
    connectorsEnabled = builder.isConnectorsEnabled() || builder.isManagedScriptsEnabled();

    network = Network.newNetwork();

    camundaContainer = createCamundaContainer(network, builder);
    containers.add(camundaContainer);

    connectorsContainer = createConnectorsContainer(network, builder);
    if (connectorsEnabled) {
      containers.add(connectorsContainer);
    }

    createAdditionalContainers(builder);

    if (isMultiTenancyEnabled) {
      LOGGER.debug(
          "Multi-tenancy has been enabled. The API is now secured and requires basic "
              + "authentication. An admin user is created. [username: '{}', password: '{}']",
          MultiTenancyConfiguration.MULTITENANCY_USER_USERNAME,
          MultiTenancyConfiguration.MULTITENANCY_USER_PASSWORD);
    }
  }

  private void createAdditionalContainers(final CamundaProcessTestRuntimeBuilderImpl builder) {
    final ContainerContext containerContext = new ContainerContext(network, containers);
    builder
        .getContainerProviders()
        .forEach(
            containerProvider -> {
              final GenericContainer<?> container =
                  containerProvider.createContainer(containerContext).withNetwork(network);
              containers.add(container);
            });
  }

  /*
   * The ES container has been removed in favor of an H2 database solution. However, the secondary
   * storage implementation is going to become configurable in the near future so we're keeping
   * this unused method in the code for now.
   * {@see https://github.com/camunda/camunda/issues/29854}
   */
  private ElasticsearchContainer createElasticsearchContainer(
      final Network network, final CamundaProcessTestRuntimeBuilderImpl builder) {
    final ElasticsearchContainer container =
        containerFactory
            .createElasticsearchContainer(
                builder.getElasticsearchDockerImageName(),
                builder.getElasticsearchDockerImageVersion())
            .withImagePullPolicy(getImagePullPolicy(builder.getElasticsearchDockerImageVersion()))
            .withLogConsumer(createContainerLogger(builder.getElasticsearchLoggerName()))
            .withNetwork(network)
            .withNetworkAliases(NETWORK_ALIAS_ELASTICSEARCH)
            .withEnv(ContainerRuntimeEnvs.ELASTICSEARCH_ENV_XPACK_SECURITY_ENABLED, "false")
            .withEnv(builder.getElasticsearchEnvVars());

    builder.getElasticsearchExposedPorts().forEach(container::addExposedPort);

    return container;
  }

  private CamundaContainer createCamundaContainer(
      final Network network, final CamundaProcessTestRuntimeBuilderImpl builder) {
    final CamundaContainer container =
        containerFactory
            .createCamundaContainer(
                builder.getCamundaDockerImageName(), builder.getCamundaDockerImageVersion())
            .withImagePullPolicy(getImagePullPolicy(builder.getCamundaDockerImageVersion()))
            .withLogConsumer(
                createContainerJsonLogger(builder.getCamundaLoggerName(), CamundaLogEntry.class))
            .withNetwork(network)
            .withNetworkAliases(NETWORK_ALIAS_CAMUNDA)
            .withAccessToHost(true);

    if (isMultiTenancyEnabled) {
      container.withMultiTenancy();
    }

    container.withEnv(builder.getCamundaEnvVars());
    container.withClusterSecrets(builder.getClusterSecrets());
    builder.getCamundaExposedPorts().forEach(container::addExposedPort);

    return container;
  }

  private ConnectorsContainer createConnectorsContainer(
      final Network network, final CamundaProcessTestRuntimeBuilderImpl builder) {
    final ConnectorsContainer container =
        newConnectorsContainer(builder)
            .withLogConsumer(
                createContainerJsonLogger(
                    builder.getConnectorsLoggerName(), ConnectorsLogEntry.class))
            .withNetwork(network)
            .withNetworkAliases(NETWORK_ALIAS_CONNECTORS)
            .withZeebeGrpcApi(CAMUNDA_GRPC_API)
            .withOperateApi(CAMUNDA_REST_API)
            .withEnv(builder.getConnectorsSecrets())
            .withAccessToHost(true);

    if (isMultiTenancyEnabled) {
      container.withMultiTenancy();
    }

    if (builder.isManagedScriptsEnabled()) {
      // Before the environment of the user, which can change it.
      container.withEnv(ManagedScriptsImage.envVars());
    }

    container.withEnv(builder.getConnectorsEnvVars());
    builder.getConnectorsExposedPorts().forEach(container::addExposedPort);

    return container;
  }

  private ConnectorsContainer newConnectorsContainer(
      final CamundaProcessTestRuntimeBuilderImpl builder) {
    final String imageName = builder.getConnectorsDockerImageName();
    final String imageVersion = builder.getConnectorsDockerImageVersion();
    if (!builder.isManagedScriptsEnabled()) {
      return containerFactory
          .createConnectorsContainer(imageName, imageVersion)
          .withImagePullPolicy(getImagePullPolicy(imageVersion));
    }
    ManagedScriptsImage.checkConnectorsVersion(imageName, imageVersion);
    // The image is built locally: the pull policy applies to its base image only.
    final ManagedScriptsImage image =
        new ManagedScriptsImage(
            imageName + ":" + imageVersion,
            builder.getManagedScriptsPythonVersion(),
            builder.getManagedScriptsNodeVersion());
    return containerFactory.createManagedScriptsConnectorsContainer(
        image, shouldAlwaysPullImage(imageVersion));
  }

  @Override
  public void start() {
    LOGGER.info(
        "Starting Camunda container runtime [{}]",
        containers.stream()
            .map(GenericContainer::getDockerImageName)
            .collect(Collectors.joining(", ")));
    final Instant startTime = Instant.now();

    containers.forEach(GenericContainer::start);

    final Instant endTime = Instant.now();
    final Duration startupTime = Duration.between(startTime, endTime);
    LOGGER.info("Camunda container runtime started in {}", startupTime);

    isStarted = true;
  }

  @Override
  public URI getCamundaRestApiAddress() {
    return getCamundaContainer().getRestApiAddress();
  }

  @Override
  public URI getCamundaGrpcApiAddress() {
    return getCamundaContainer().getGrpcApiAddress();
  }

  @Override
  public URI getCamundaMonitoringApiAddress() {
    return getCamundaContainer().getMonitoringApiAddress();
  }

  @Override
  public URI getConnectorsRestApiAddress() {
    if (connectorsEnabled) {
      return getConnectorsContainer().getRestApiAddress();
    } else {
      return DISABLED_CONNECTORS_ADDRESS;
    }
  }

  @Override
  public CamundaClientBuilderFactory getCamundaClientBuilderFactory() {
    return () ->
        camundaClientBuilderFactory
            .get()
            .restAddress(getCamundaRestApiAddress())
            .grpcAddress(getCamundaGrpcApiAddress());
  }

  @Override
  public Topology waitUntilClusterReady(final Duration timeout) {
    return CamundaRuntimeHealthChecker.waitUntilClusterReady(
        getCamundaClientBuilderFactory(), timeout);
  }

  public CamundaContainer getCamundaContainer() {
    return camundaContainer;
  }

  public ConnectorsContainer getConnectorsContainer() {
    return connectorsContainer;
  }

  @Override
  public void close() throws Exception {
    LOGGER.info("Stopping Camunda container runtime");
    final Instant startTime = Instant.now();

    // Stop containers in reverse order to ensure dependencies are stopped after the containers
    // depending on them have been stopped
    Collections.reverse(containers);
    containers.forEach(GenericContainer::stop);

    network.close();

    final Instant endTime = Instant.now();
    final Duration shutdownTime = Duration.between(startTime, endTime);
    LOGGER.info("Camunda container runtime stopped in {}", shutdownTime);

    containers.clear();
  }

  public boolean isStarted() {
    return isStarted;
  }

  private static Slf4jLogConsumer createContainerLogger(final String name) {
    final Logger logger = LoggerFactory.getLogger(name);
    return new Slf4jLogConsumer(logger, true);
  }

  private static <T extends LogEntry> Slf4jJsonLogConsumer createContainerJsonLogger(
      final String name, final Class<T> logEntryType) {
    final Logger logger = LoggerFactory.getLogger(name);
    return new Slf4jJsonLogConsumer(logger, logEntryType);
  }

  private static ImagePullPolicy getImagePullPolicy(final String imageVersion) {
    return shouldAlwaysPullImage(imageVersion)
        ? PullPolicy.alwaysPull()
        : PullPolicy.defaultPolicy();
  }

  static boolean shouldAlwaysPullImage(final String imageVersion) {
    if (imageVersion == null) {
      return false;
    }
    final String normalizedVersion = imageVersion.toLowerCase(Locale.ROOT);
    return normalizedVersion.contains("snapshot") || normalizedVersion.contains("latest");
  }

  public static CamundaProcessTestRuntimeBuilderImpl newBuilder() {
    return new CamundaProcessTestRuntimeBuilderImpl();
  }

  public static CamundaProcessTestRuntime newDefaultRuntime() {
    return newBuilder().build();
  }

  private static final class ContainerContext implements CamundaProcessTestContainerContext {

    private final Network network;
    private final Collection<GenericContainer<?>> containers;

    public ContainerContext(
        final Network network, final Collection<GenericContainer<?>> containers) {
      this.network = network;
      this.containers = containers;
    }

    @Override
    public Network getNetwork() {
      return network;
    }

    @Override
    public Collection<GenericContainer<?>> getContainers() {
      return Collections.unmodifiableCollection(containers);
    }
  }
}
