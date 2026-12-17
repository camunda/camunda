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

import io.camunda.client.CamundaClient;
import io.camunda.client.CamundaClientBuilder;
import io.camunda.client.CamundaClientConfiguration;
import io.camunda.client.api.response.Topology;
import io.camunda.process.test.api.CamundaClientBuilderFactory;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CamundaProcessTestRemoteRuntime implements CamundaProcessTestRuntime {

  private static final Logger LOGGER =
      LoggerFactory.getLogger(CamundaProcessTestRemoteRuntime.class);

  private static final int MAX_PHYSICAL_TENANT_ID_LENGTH = 64;
  private static final Pattern PHYSICAL_TENANT_ID_PATTERN =
      Pattern.compile("[a-z0-9]{1," + MAX_PHYSICAL_TENANT_ID_LENGTH + "}");

  private final URI camundaRestApiAddress;
  private final URI camundaGrpcApiAddress;
  private final URI camundaMonitoringApiAddress;
  private final URI connectorsRestApiAddress;
  private final Duration runtimeConnectionTimeout;
  private final CamundaClientBuilderFactory camundaClientBuilderFactory;
  private final String physicalTenantId;

  public CamundaProcessTestRemoteRuntime(final CamundaProcessTestRuntimeBuilderImpl builder) {
    final CamundaClientBuilderFactory configuredClientBuilderFactory =
        builder.getConfiguredCamundaClientBuilderFactory();
    physicalTenantId = normalize(builder.getRemotePhysicalTenantId());
    camundaMonitoringApiAddress = builder.getRemoteCamundaMonitoringApiAddress();
    connectorsRestApiAddress = builder.getRemoteConnectorsRestApiAddress();
    runtimeConnectionTimeout = builder.getRemoteRuntimeConnectionTimeout();

    // The physical tenant doesn't change the addresses, so one client is enough to read them and
    // the physical tenant of the client.
    final CamundaClientConfiguration clientConfiguration =
        getClientConfiguration(configuredClientBuilderFactory);
    camundaClientBuilderFactory =
        applyPhysicalTenantId(
            configuredClientBuilderFactory,
            physicalTenantId,
            clientConfiguration.getPhysicalTenantId());
    camundaRestApiAddress = clientConfiguration.getRestAddress();
    camundaGrpcApiAddress = clientConfiguration.getGrpcAddress();

    if (!builder.getClusterSecrets().isEmpty()) {
      LOGGER.warn(
          "Cluster secrets detected, but ignored. Providing cluster secrets with a remote "
              + "Camunda runtime has no effect because the remote cluster owns its secret store. "
              + "Instead, configure the secret store of the remote cluster.");
    }

    if (builder.isMultiTenancyEnabled()) {
      LOGGER.warn(
          "Multitenancy detected, but not enabled. Activating multitenancy with a remote "
              + "Camunda runtime has no effect. This feature is only supported for self-managed "
              + "Camunda runtimes. Instead, make sure to configure the CamundaRuntimeConfiguration "
              + "with all parameters necessary to authenticate the CamundaClient against the remote "
              + "runtime.");
    }
  }

  @Override
  public Optional<String> getPhysicalTenantId() {
    return Optional.ofNullable(physicalTenantId);
  }

  @Override
  public void start() {
    // nothing to start. the runtime is managed remotely.
    LOGGER.info(
        "Connecting to remote runtime. [Camunda REST: {}, Camunda gRPC: {}, Camunda Monitoring: {}, Connectors REST: {}, Physical tenant: {}]",
        camundaRestApiAddress,
        camundaGrpcApiAddress,
        camundaMonitoringApiAddress,
        connectorsRestApiAddress,
        physicalTenantId);

    // check connection to remote runtime
    try {
      final Topology topology = waitUntilClusterReady(runtimeConnectionTimeout);
      LOGGER.info("Remote Camunda runtime connected. [version: {}]", topology.getGatewayVersion());
    } catch (final RuntimeException e) {
      throw new RuntimeException("Failed to connect to remote Camunda runtime.", e);
    }
  }

  @Override
  public URI getCamundaRestApiAddress() {
    return camundaRestApiAddress;
  }

  @Override
  public URI getCamundaGrpcApiAddress() {
    return camundaGrpcApiAddress;
  }

  @Override
  public URI getCamundaMonitoringApiAddress() {
    return camundaMonitoringApiAddress;
  }

  @Override
  public URI getConnectorsRestApiAddress() {
    return connectorsRestApiAddress;
  }

  @Override
  public CamundaClientBuilderFactory getCamundaClientBuilderFactory() {
    return camundaClientBuilderFactory;
  }

  @Override
  public Topology waitUntilClusterReady(final Duration timeout) {
    return CamundaRuntimeHealthChecker.waitUntilClusterReady(camundaClientBuilderFactory, timeout);
  }

  private static String normalize(final String physicalTenantId) {
    // null means the property is not set. A blank ID is invalid: treating it as "not set" would
    // purge the whole cluster instead of the physical tenant the user intended to use.
    if (physicalTenantId == null) {
      return null;
    }

    final String trimmed = physicalTenantId.trim();
    if (!PHYSICAL_TENANT_ID_PATTERN.matcher(trimmed).matches()) {
      // fail fast with a clear message instead of a rejected request after the runtime started
      throw new IllegalArgumentException(
          String.format(
              "Invalid physical tenant ID '%s' for the remote runtime. It must be lowercase "
                  + "alphanumeric ([a-z0-9]+) and at most %d characters.",
              trimmed, MAX_PHYSICAL_TENANT_ID_LENGTH));
    }
    return trimmed;
  }

  /**
   * Sets the physical tenant on the clients of the runtime, so that the user doesn't need to
   * configure it twice. Fails if the client is explicitly configured with a different one.
   */
  private static CamundaClientBuilderFactory applyPhysicalTenantId(
      final CamundaClientBuilderFactory clientBuilderFactory,
      final String physicalTenantId,
      final String clientPhysicalTenantId) {
    if (physicalTenantId == null) {
      return clientBuilderFactory;
    }

    // A blank value of the client is a mismatch as well, not an unset one. The client applies it
    // again when it is built, e.g. from an empty CAMUNDA_PHYSICAL_TENANT_ID, which would send its
    // requests to another physical tenant than the one that is purged.
    if (clientPhysicalTenantId != null && !clientPhysicalTenantId.equals(physicalTenantId)) {
      throw new IllegalStateException(
          String.format(
              "The physical tenant of the remote runtime ('%s') doesn't match the physical tenant "
                  + "of the client ('%s'). Configure the same physical tenant, or configure it "
                  + "only for the remote runtime.",
              physicalTenantId, clientPhysicalTenantId));
    }

    return () -> clientBuilderFactory.get().physicalTenantId(physicalTenantId);
  }

  private static CamundaClientConfiguration getClientConfiguration(
      final Supplier<CamundaClientBuilder> camundaClientBuilderSupplier) {
    final CamundaClientBuilder clientBuilder = camundaClientBuilderSupplier.get();
    try (final CamundaClient camundaClient = clientBuilder.build()) {
      return camundaClient.getConfiguration();
    }
  }

  @Override
  public void close() throws Exception {
    // nothing to close. the runtime is managed remotely.
  }
}
