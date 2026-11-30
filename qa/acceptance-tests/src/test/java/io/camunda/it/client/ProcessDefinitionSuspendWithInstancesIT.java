/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.client;

import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.it.util.TestHelper.startProcessInstance;
import static io.camunda.it.util.TestHelper.waitForBatchOperationCompleted;
import static io.camunda.it.util.TestHelper.waitForBatchOperationStatus;
import static io.camunda.it.util.TestHelper.waitForProcessInstance;
import static io.camunda.it.util.TestHelper.waitForProcessInstancesToBeSuspended;
import static io.camunda.it.util.TestHelper.waitForProcessInstancesToStart;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.Process;
import io.camunda.client.api.search.enums.BatchOperationItemState;
import io.camunda.client.api.search.enums.BatchOperationState;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.client.api.search.response.BatchOperationItems.BatchOperationItem;
import io.camunda.client.api.search.response.ProcessInstance;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.test.util.Strings;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * Proves that suspending or resuming a process definition with {@code includeProcessInstances}
 * changes the instances of exactly the affected versions, through the batch operation that the
 * response points to, observed in secondary storage.
 */
@MultiDbTest
public class ProcessDefinitionSuspendWithInstancesIT {

  private static CamundaClient camundaClient;

  @Test
  void shouldSuspendInstancesWithDefinition() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final var definition = deployWaitingProcess(processId);
    final var keys = startInstances(processId, 3);

    // when
    final var batchOperationKey =
        camundaClient
            .newSuspendProcessDefinitionCommand()
            .processDefinitionKey(definition.getProcessDefinitionKey())
            .includeProcessInstances(true)
            .send()
            .join()
            .getBatchOperationKey();

    // then
    waitForBatchOperationCompleted(camundaClient, batchOperationKey, 3, 0);
    waitForProcessInstancesToBeSuspended(
        camundaClient, f -> f.processInstanceKey(k -> k.in(keys)), 3);
    assertThat(getBatchItemKeys(batchOperationKey)).containsExactlyInAnyOrderElementsOf(keys);
  }

  @Test
  void shouldResumeInstancesWithDefinition() {
    // given - a suspended definition with suspended instances
    final var processId = Strings.newRandomValidBpmnId();
    final var definition = deployWaitingProcess(processId);
    final var keys = startInstances(processId, 3);
    camundaClient
        .newSuspendProcessDefinitionCommand()
        .processDefinitionKey(definition.getProcessDefinitionKey())
        .includeProcessInstances(true)
        .send()
        .join();
    waitForProcessInstancesToBeSuspended(
        camundaClient, f -> f.processInstanceKey(k -> k.in(keys)), 3);

    // when
    final var batchOperationKey =
        camundaClient
            .newResumeProcessDefinitionCommand()
            .processDefinitionKey(definition.getProcessDefinitionKey())
            .includeProcessInstances(true)
            .send()
            .join()
            .getBatchOperationKey();

    // then
    waitForBatchOperationCompleted(camundaClient, batchOperationKey, 3, 0);
    waitForProcessInstance(
        camundaClient,
        f -> f.processInstanceKey(k -> k.in(keys)),
        instances ->
            assertThat(instances)
                .hasSize(3)
                .extracting(ProcessInstance::getState)
                .containsOnly(ProcessInstanceState.ACTIVE));
    assertThat(getBatchItemKeys(batchOperationKey)).containsExactlyInAnyOrderElementsOf(keys);
  }

  @Test
  void shouldNotSuspendInstancesOfOtherVersions() {
    // given - instances of v1 and v2
    final var processId = Strings.newRandomValidBpmnId();
    deployWaitingProcess(processId);
    final var v1Keys = startInstances(processId, 2);
    final var v2 = deployWaitingProcess(processId);
    final var v2Keys =
        IntStream.range(0, 2)
            .mapToObj(
                i ->
                    startProcessInstance(camundaClient, v2.getProcessDefinitionKey())
                        .getProcessInstanceKey())
            .toList();
    waitForProcessInstancesToStart(
        camundaClient, f -> f.processInstanceKey(k -> k.in(v2Keys)), v2Keys.size());

    // when
    final var batchOperationKey =
        camundaClient
            .newSuspendProcessDefinitionCommand()
            .processDefinitionKey(v2.getProcessDefinitionKey())
            .includeProcessInstances(true)
            .send()
            .join()
            .getBatchOperationKey();

    // then
    waitForBatchOperationCompleted(camundaClient, batchOperationKey, 2, 0);
    waitForProcessInstancesToBeSuspended(
        camundaClient, f -> f.processInstanceKey(k -> k.in(v2Keys)), 2);
    assertThat(getBatchItemKeys(batchOperationKey)).containsExactlyInAnyOrderElementsOf(v2Keys);
    assertThat(
            camundaClient
                .newProcessInstanceSearchRequest()
                .filter(f -> f.processInstanceKey(k -> k.in(v1Keys)))
                .send()
                .join()
                .items())
        .hasSize(2)
        .extracting(ProcessInstance::getState)
        .containsOnly(ProcessInstanceState.ACTIVE);
  }

  @Test
  void shouldSuspendCalledInstancesOfDefinitionButNotTheirParent() {
    // given - a parent instance waiting on a child instance of the definition to suspend; the child
    // is a root of its own process instance tree, so it is an instance of the definition
    final var childProcessId = Strings.newRandomValidBpmnId();
    final var parentProcessId = Strings.newRandomValidBpmnId();
    final var child = deployWaitingProcess(childProcessId);
    deployProcessAndWaitForIt(
        camundaClient,
        Bpmn.createExecutableProcess(parentProcessId)
            .startEvent()
            .callActivity("call", c -> c.zeebeProcessId(childProcessId))
            .endEvent()
            .done(),
        parentProcessId + ".bpmn");
    final long parentKey =
        startProcessInstance(camundaClient, parentProcessId).getProcessInstanceKey();
    final var childKey = new AtomicReference<Long>();
    Awaitility.await("child process instance is exported to the search index")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var items =
                  camundaClient
                      .newProcessInstanceSearchRequest()
                      .filter(f -> f.parentProcessInstanceKey(parentKey))
                      .send()
                      .join()
                      .items();
              assertThat(items).hasSize(1);
              childKey.set(items.getFirst().getProcessInstanceKey());
            });
    waitForProcessInstancesToStart(camundaClient, f -> f.processInstanceKey(parentKey), 1);

    // when
    final var batchOperationKey =
        camundaClient
            .newSuspendProcessDefinitionCommand()
            .processDefinitionKey(child.getProcessDefinitionKey())
            .includeProcessInstances(true)
            .send()
            .join()
            .getBatchOperationKey();

    // then - only the child is changed, the parent of another definition keeps running
    waitForBatchOperationStatus(camundaClient, batchOperationKey, BatchOperationState.COMPLETED);
    Awaitility.await("batch item of the child is completed")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .untilAsserted(
            () ->
                assertThat(
                        camundaClient
                            .newBatchOperationItemsSearchRequest()
                            .filter(f -> f.batchOperationKey(batchOperationKey))
                            .send()
                            .join()
                            .items())
                    .singleElement()
                    .satisfies(
                        item -> {
                          assertThat(item.getItemKey()).isEqualTo(childKey.get());
                          assertThat(item.getStatus()).isEqualTo(BatchOperationItemState.COMPLETED);
                        }));
    waitForProcessInstancesToBeSuspended(
        camundaClient, f -> f.processInstanceKey(childKey.get()), 1);
    assertThat(getState(parentKey)).isEqualTo(ProcessInstanceState.ACTIVE);
  }

  private static Process deployWaitingProcess(final String processId) {
    final var jobType = Strings.newRandomValidBpmnId();
    return deployProcessAndWaitForIt(
        camundaClient,
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", t -> t.zeebeJobType(jobType))
            .endEvent()
            .done(),
        processId + ".bpmn");
  }

  private static List<Long> startInstances(final String processId, final int count) {
    final var keys =
        IntStream.range(0, count)
            .mapToObj(i -> startProcessInstance(camundaClient, processId).getProcessInstanceKey())
            .toList();
    waitForProcessInstancesToStart(
        camundaClient, f -> f.processInstanceKey(k -> k.in(keys)), count);
    return keys;
  }

  private static List<Long> getBatchItemKeys(final String batchOperationKey) {
    return camundaClient
        .newBatchOperationItemsSearchRequest()
        .filter(f -> f.batchOperationKey(batchOperationKey))
        .send()
        .join()
        .items()
        .stream()
        .map(BatchOperationItem::getItemKey)
        .toList();
  }

  private static ProcessInstanceState getState(final long processInstanceKey) {
    return camundaClient.newProcessInstanceGetRequest(processInstanceKey).send().join().getState();
  }
}
