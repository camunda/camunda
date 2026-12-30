/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions.seeds;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.it.util.TestHelper;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.util.Map;
import java.util.UUID;

/** Seeds for the process definition, process instance and conditional recipes. */
final class ProcessSeeds {

  private ProcessSeeds() {}

  static Map<String, Seed> seeds() {
    return Map.of(
        "processDefinition", ctx -> processDefinition(ctx.admin()),
        "processInstance", ctx -> processInstance(ctx.admin()),
        "completedProcessInstance", ctx -> completedProcessInstance(ctx.admin()),
        "suspendedProcessInstance", ctx -> suspendedProcessInstance(ctx.admin()),
        "incidentProcessInstance", ctx -> incidentProcessInstance(ctx.admin()),
        "migratable", ctx -> migratable(ctx.admin()),
        "messageProcessInstance", ctx -> messageProcessInstance(ctx.admin()),
        "conditionalProcess", ctx -> conditionalProcess(ctx.admin()));
  }

  /** Deploys a process with one user task named {@code task}; returns the definition key. */
  private static long deployUserTaskProcess(
      final CamundaClient admin, final String processId, final String name) {
    final var model =
        Bpmn.createExecutableProcess(processId)
            .name(name)
            .startEvent()
            .userTask("task")
            .zeebeUserTask()
            .endEvent()
            .done();
    return admin
        .newDeployResourceCommand()
        .addProcessModel(model, processId + ".bpmn")
        .send()
        .join()
        .getProcesses()
        .getFirst()
        .getProcessDefinitionKey();
  }

  /** A deployed process definition with one user task, no instances. */
  private static Map<String, String> processDefinition(final CamundaClient admin) {
    final var processId = "drift-definition-" + UUID.randomUUID();
    final var key = deployUserTaskProcess(admin, processId, processId);
    return Map.of("key", String.valueOf(key), "id", processId);
  }

  /** An active instance, waiting at a user task, with one variable. */
  private static Map<String, String> processInstance(final CamundaClient admin) {
    final var processId = "drift-instance-" + UUID.randomUUID();
    deployUserTaskProcess(admin, processId, processId);
    final var instance =
        admin
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .variables(Map.of("driftVariable", 1))
            .send()
            .join();
    return Map.of(
        "key", String.valueOf(instance.getProcessInstanceKey()),
        "processDefinitionKey", String.valueOf(instance.getProcessDefinitionKey()),
        "processDefinitionId", instance.getBpmnProcessId());
  }

  /** A process that has no wait state, so its instance completes on creation. */
  private static Map<String, String> completedProcessInstance(final CamundaClient admin) {
    final var processId = "drift-completed-" + UUID.randomUUID();
    admin
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId).startEvent().endEvent().done(),
            processId + ".bpmn")
        .send()
        .join();
    final var key =
        admin
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .send()
            .join()
            .getProcessInstanceKey();
    TestHelper.waitForProcessInstancesToBeCompleted(admin, f -> f.processInstanceKey(key), 1);
    return Map.of("key", String.valueOf(key));
  }

  /** An instance suspended by the admin, so it can be resumed. */
  private static Map<String, String> suspendedProcessInstance(final CamundaClient admin) {
    final var key = Long.parseLong(processInstance(admin).get("key"));
    admin.newSuspendProcessInstanceCommand(key).send().join();
    TestHelper.waitForProcessInstancesToBeSuspended(admin, f -> f.processInstanceKey(key), 1);
    return Map.of("key", String.valueOf(key));
  }

  /** An instance with an incident: its only outgoing flow has a condition that is false. */
  private static Map<String, String> incidentProcessInstance(final CamundaClient admin) {
    final var processId = "drift-incident-" + UUID.randomUUID();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .exclusiveGateway()
            .condition("=false")
            .userTask("task")
            .zeebeUserTask()
            .endEvent()
            .done();
    admin.newDeployResourceCommand().addProcessModel(model, processId + ".bpmn").send().join();
    final var key =
        admin
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .send()
            .join()
            .getProcessInstanceKey();
    TestHelper.waitForProcessInstance(
        admin,
        f -> f.processInstanceKey(key),
        items -> assertThat(items.getFirst().getHasIncident()).isTrue());
    return Map.of("key", String.valueOf(key));
  }

  /** An instance waiting for a message, so the message subscription statistics have a row. */
  private static Map<String, String> messageProcessInstance(final CamundaClient admin) {
    final var processId = "drift-message-" + UUID.randomUUID();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .intermediateCatchEvent(
                "catch",
                e ->
                    e.message(
                        m -> m.name(processId).zeebeCorrelationKeyExpression("\"drift-key\"")))
            .endEvent()
            .done();
    admin.newDeployResourceCommand().addProcessModel(model, processId + ".bpmn").send().join();
    final var instance =
        admin.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    return Map.of(
        "key", String.valueOf(instance.getProcessInstanceKey()), "processDefinitionId", processId);
  }

  /**
   * A process whose only start event is conditional on {@code drift = 1}, so evaluating
   * conditionals with that variable matches it and needs permission to start an instance.
   */
  private static Map<String, String> conditionalProcess(final CamundaClient admin) {
    final var processId = "drift-conditional-" + UUID.randomUUID();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .condition(c -> c.condition("=drift = 1"))
            .endEvent()
            .done();
    final var key =
        admin
            .newDeployResourceCommand()
            .addProcessModel(model, processId + ".bpmn")
            .send()
            .join()
            .getProcesses()
            .getFirst()
            .getProcessDefinitionKey();
    return Map.of("key", String.valueOf(key), "id", processId);
  }

  /** An instance on version 1 of a process, and the key of version 2 to migrate it to. */
  private static Map<String, String> migratable(final CamundaClient admin) {
    final var processId = "drift-migrate-" + UUID.randomUUID();
    final var sourceKey = deployUserTaskProcess(admin, processId, "v1");
    final var targetKey = deployUserTaskProcess(admin, processId, "v2");
    final var key =
        admin
            .newCreateInstanceCommand()
            .processDefinitionKey(sourceKey)
            .send()
            .join()
            .getProcessInstanceKey();
    TestHelper.waitForUserTask(admin, f -> f.processInstanceKey(key).state(UserTaskState.CREATED));
    return Map.of(
        "key", String.valueOf(key), "targetProcessDefinitionKey", String.valueOf(targetKey));
  }
}
