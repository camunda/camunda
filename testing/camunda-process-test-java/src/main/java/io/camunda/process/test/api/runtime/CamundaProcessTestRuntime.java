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

import io.camunda.client.api.response.Topology;
import io.camunda.process.test.api.CamundaClientBuilderFactory;
import io.camunda.process.test.impl.runtime.CamundaProcessTestContainerRuntime;
import java.net.URI;
import java.time.Duration;
import java.util.Optional;

/**
 * The Camunda runtime that process tests run against, for example, a managed runtime in Docker
 * containers or a remote runtime. Create a runtime with {@link #newBuilder()}.
 *
 * <p>Call {@link #start()} before the first test and {@link #close()} after the last one.
 */
public interface CamundaProcessTestRuntime extends AutoCloseable {

  /**
   * Creates a builder to configure and build a runtime.
   *
   * @return a new builder
   */
  static CamundaProcessTestRuntimeBuilder newBuilder() {
    return CamundaProcessTestContainerRuntime.newBuilder();
  }

  /** Starts the runtime. */
  void start();

  /**
   * Returns the address of the Camunda REST API.
   *
   * @return the REST API address
   */
  URI getCamundaRestApiAddress();

  /**
   * Returns the address of the Camunda gRPC API.
   *
   * @return the gRPC API address
   */
  URI getCamundaGrpcApiAddress();

  /**
   * Returns the address of the Camunda monitoring API.
   *
   * @return the monitoring API address
   */
  URI getCamundaMonitoringApiAddress();

  /**
   * Returns the address of the Connectors REST API.
   *
   * @return the Connectors REST API address
   */
  URI getConnectorsRestApiAddress();

  /**
   * Returns the physical tenant that the tests run on. A dedicated physical tenant isolates the
   * test runs from the other data of the runtime.
   *
   * <p>Only a remote runtime can run on a dedicated physical tenant. Other runtimes start their own
   * cluster and return an empty value.
   *
   * @return the ID of the physical tenant, or empty if the runtime has no dedicated physical tenant
   */
  default Optional<String> getPhysicalTenantId() {
    return Optional.empty();
  }

  /**
   * Returns the factory that creates the builder of a client for the runtime.
   *
   * @return the client builder factory
   */
  CamundaClientBuilderFactory getCamundaClientBuilderFactory();

  /**
   * Waits until the runtime is ready (all partitions healthy, at least one partition available).
   * Throws a {@link RuntimeException} if the runtime does not become ready within the timeout.
   *
   * @param timeout maximum time to wait
   * @return the cluster {@link Topology} once ready
   */
  Topology waitUntilClusterReady(final Duration timeout);

  /** Stops the runtime and releases its resources. */
  @Override
  void close() throws Exception;
}
