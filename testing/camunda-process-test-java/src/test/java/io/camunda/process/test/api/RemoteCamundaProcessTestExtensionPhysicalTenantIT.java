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
package io.camunda.process.test.api;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.process.test.api.assertions.ProcessInstanceSelectors;
import io.camunda.process.test.impl.containers.CamundaContainer;
import io.camunda.process.test.impl.containers.CamundaContainer.H2Configuration;
import io.camunda.process.test.impl.containers.ContainerFactory;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRuntimeDefaults;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Runs the tests on a dedicated physical tenant of a "remote" Camunda container that is not managed
 * by the Camunda process test extension. The container also has the default physical tenant, which
 * holds data that must survive the data deletion after each test.
 */
@Testcontainers
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
public class RemoteCamundaProcessTestExtensionPhysicalTenantIT {

  private static final String PHYSICAL_TENANT_ID = "cpt";
  private static final String PHYSICAL_TENANT_ENV_PREFIX =
      "CAMUNDA_PHYSICALTENANTS_" + PHYSICAL_TENANT_ID.toUpperCase() + "_DATA_SECONDARYSTORAGE_";

  private static final String PROCESS_ID = "process";
  private static final BpmnModelInstance PROCESS =
      Bpmn.createExecutableProcess(PROCESS_ID)
          .startEvent("start")
          .serviceTask("task", t -> t.name("Task").zeebeJobType("task"))
          .endEvent("end")
          .done();

  // The process instances created in the default physical tenant by the tests so far. The default
  // physical tenant is not purged, so they must all still exist.
  private static final List<Long> DEFAULT_TENANT_PROCESS_INSTANCE_KEYS = new ArrayList<>();

  // 1: Start the Camunda container with the default physical tenant and an additional one
  @Order(0)
  @Container
  private static final CamundaContainer REMOTE_CAMUNDA_CONTAINER =
      new ContainerFactory()
          .createCamundaContainer(
              CamundaProcessTestRuntimeDefaults.CAMUNDA_DOCKER_IMAGE_NAME,
              CamundaProcessTestRuntimeDefaults.CAMUNDA_DOCKER_IMAGE_VERSION)
          // each physical tenant needs its own secondary storage
          .withEnv(PHYSICAL_TENANT_ENV_PREFIX + "TYPE", H2Configuration.DATABASE_TYPE)
          .withEnv(
              PHYSICAL_TENANT_ENV_PREFIX + "RDBMS_URL",
              H2Configuration.databaseUrL(UUID.randomUUID()))
          .withEnv(PHYSICAL_TENANT_ENV_PREFIX + "RDBMS_USERNAME", H2Configuration.DATABASE_USERNAME)
          .withEnv(PHYSICAL_TENANT_ENV_PREFIX + "RDBMS_PASSWORD", H2Configuration.DATABASE_PASSWORD)
          .withEnv(
              PHYSICAL_TENANT_ENV_PREFIX + "RDBMS_FLUSHINTERVAL",
              H2Configuration.RDBMS_FLUSH_INTERVAL);

  // 2: Bind the extension to the Camunda container
  @Order(1)
  @RegisterExtension
  private static final BindCamundaProcessTestExtension BIND_EXTENSION_TO_REMOTE =
      new BindCamundaProcessTestExtension();

  // 3: Start the extension and connect to the physical tenant of the Camunda container
  @Order(2)
  @RegisterExtension
  private static final CamundaProcessTestExtension EXTENSION =
      new CamundaProcessTestExtension()
          .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
          .withRemotePhysicalTenantId(PHYSICAL_TENANT_ID);

  // to be injected
  private CamundaClient client;
  private CamundaProcessTestContext processTestContext;

  @BeforeEach
  void createDefaultTenantProcessInstance() {
    // the data deletion after a test must not delete this process instance
    try (final CamundaClient defaultTenantClient = newDefaultTenantClient()) {
      final long processInstanceKey = deployAndStartProcess(defaultTenantClient);
      DEFAULT_TENANT_PROCESS_INSTANCE_KEYS.add(processInstanceKey);

      Awaitility.await("process instance is visible in the default physical tenant")
          .atMost(Duration.ofSeconds(30))
          .untilAsserted(
              () ->
                  assertThat(getProcessInstanceKeys(defaultTenantClient))
                      .as("process instances of the default physical tenant")
                      .contains(processInstanceKey));
    }
  }

  @Test
  @Order(1)
  void shouldRunProcessInPhysicalTenant() {
    // given
    assertThat(client.getConfiguration().getPhysicalTenantId())
        .as("physical tenant of the client")
        .isEqualTo(PHYSICAL_TENANT_ID);

    // the job worker handles the jobs of the physical tenant only
    processTestContext.mockJobWorker("task").thenComplete();

    // when
    final long processInstanceKey = deployAndStartProcess(client);

    // then
    CamundaAssert.assertThatProcessInstance(ProcessInstanceSelectors.byKey(processInstanceKey))
        .isCompleted()
        .hasCompletedElementsInOrder("start", "task", "end");
  }

  @Test
  @Order(2)
  void shouldDeleteDataOfPhysicalTenantOnly() {
    // given: the data deletion after the previous test

    // then: the data of the physical tenant is deleted
    Awaitility.await("data of the physical tenant is deleted")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              assertThat(getProcessInstanceKeys(client))
                  .as("process instances of the physical tenant '%s'", PHYSICAL_TENANT_ID)
                  .isEmpty();
              assertThat(client.newProcessDefinitionSearchRequest().send().join().items())
                  .as("process definitions of the physical tenant '%s'", PHYSICAL_TENANT_ID)
                  .isEmpty();
            });

    // and: the process instances of the default physical tenant are kept, including the one from
    // the previous test (the keys restart after a purge, so a purged one is not recreated by the
    // next test with the same key)
    try (final CamundaClient defaultTenantClient = newDefaultTenantClient()) {
      assertThat(getProcessInstanceKeys(defaultTenantClient))
          .as("process instances of the default physical tenant")
          .containsExactlyInAnyOrderElementsOf(DEFAULT_TENANT_PROCESS_INSTANCE_KEYS);
    }
  }

  private static long deployAndStartProcess(final CamundaClient camundaClient) {
    camundaClient.newDeployResourceCommand().addProcessModel(PROCESS, "process.bpmn").send().join();

    return camundaClient
        .newCreateInstanceCommand()
        .bpmnProcessId(PROCESS_ID)
        .latestVersion()
        .send()
        .join()
        .getProcessInstanceKey();
  }

  private static List<Long> getProcessInstanceKeys(final CamundaClient camundaClient) {
    return camundaClient.newProcessInstanceSearchRequest().send().join().items().stream()
        .map(ProcessInstance::getProcessInstanceKey)
        .collect(Collectors.toList());
  }

  private static CamundaClient newDefaultTenantClient() {
    return CamundaClient.newClientBuilder()
        .restAddress(REMOTE_CAMUNDA_CONTAINER.getRestApiAddress())
        .grpcAddress(REMOTE_CAMUNDA_CONTAINER.getGrpcApiAddress())
        .build();
  }

  private static final class BindCamundaProcessTestExtension implements BeforeAllCallback {

    @Override
    public void beforeAll(final ExtensionContext context) {
      // the physical tenant is configured at the runtime, not at the client
      EXTENSION
          .withCamundaClientBuilderFactory(
              () ->
                  CamundaClient.newClientBuilder()
                      .restAddress(REMOTE_CAMUNDA_CONTAINER.getRestApiAddress())
                      .grpcAddress(REMOTE_CAMUNDA_CONTAINER.getGrpcApiAddress()))
          .withRemoteCamundaMonitoringApiAddress(
              REMOTE_CAMUNDA_CONTAINER.getMonitoringApiAddress());
    }
  }
}
