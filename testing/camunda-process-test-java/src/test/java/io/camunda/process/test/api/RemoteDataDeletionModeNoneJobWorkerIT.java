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

import static io.camunda.process.test.api.CamundaAssert.assertThatProcessInstance;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ProcessInstanceEvent;
import io.camunda.process.test.impl.containers.CamundaContainer;
import io.camunda.process.test.impl.containers.ContainerFactory;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRuntimeDefaults;
import io.camunda.zeebe.model.bpmn.Bpmn;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Like {@link DataDeletionModeNoneJobWorkerIT}, but on a remote runtime, which CPT can't clean up:
 * only the closed job worker can cancel its pending activations.
 */
@Testcontainers
public class RemoteDataDeletionModeNoneJobWorkerIT {

  // Shared on purpose: a stale job worker of a previous repetition can only take the job of the
  // next one if both use the same job type.
  private static final String JOB_TYPE = "remote-data-deletion-mode-none-job";

  @Order(0)
  @Container
  private static final CamundaContainer REMOTE_CAMUNDA_CONTAINER =
      new ContainerFactory()
          .createCamundaContainer(
              CamundaProcessTestRuntimeDefaults.CAMUNDA_DOCKER_IMAGE_NAME,
              CamundaProcessTestRuntimeDefaults.CAMUNDA_DOCKER_IMAGE_VERSION);

  @Order(1)
  @RegisterExtension
  private static final BindCamundaProcessTestExtension BIND_EXTENSION_TO_REMOTE =
      new BindCamundaProcessTestExtension();

  @Order(2)
  @RegisterExtension
  private static final CamundaProcessTestExtension EXTENSION =
      new CamundaProcessTestExtension()
          .withRuntimeMode(CamundaProcessTestRuntimeMode.REMOTE)
          .withDataDeletionMode(DataDeletionMode.NONE);

  private CamundaClient client;

  @BeforeEach
  void deployProcess() {
    client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess("process")
                .startEvent()
                .serviceTask("task", task -> task.zeebeJobType(JOB_TYPE))
                .endEvent()
                .done(),
            "process.bpmn")
        .send()
        .join();
  }

  @RepeatedTest(3)
  void shouldCompleteJobWithRestJobWorker() {
    // given - the job worker is closed with the client after the test case
    client
        .newWorker()
        .jobType(JOB_TYPE)
        .handler((jobClient, job) -> jobClient.newCompleteCommand(job).send().join())
        .streamEnabled(false)
        .open();

    // when
    final ProcessInstanceEvent processInstance =
        client.newCreateInstanceCommand().bpmnProcessId("process").latestVersion().send().join();

    // then
    assertThatProcessInstance(processInstance).isCompleted();
  }

  private static final class BindCamundaProcessTestExtension implements BeforeAllCallback {

    @Override
    public void beforeAll(final ExtensionContext context) {
      EXTENSION
          .withRemoteCamundaClientBuilderFactory(
              () ->
                  CamundaClient.newClientBuilder()
                      .restAddress(REMOTE_CAMUNDA_CONTAINER.getRestApiAddress())
                      .grpcAddress(REMOTE_CAMUNDA_CONTAINER.getGrpcApiAddress()))
          .withRemoteCamundaMonitoringApiAddress(
              REMOTE_CAMUNDA_CONTAINER.getMonitoringApiAddress());
    }
  }
}
