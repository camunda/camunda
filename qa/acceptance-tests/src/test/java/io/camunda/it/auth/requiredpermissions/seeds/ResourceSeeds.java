/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions.seeds;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.UserTaskState;
import io.camunda.it.util.TestHelper;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.util.Map;
import java.util.UUID;

/** Seeds for the user task recipes. */
final class ResourceSeeds {

  private ResourceSeeds() {}

  static Map<String, Seed> seeds() {
    return Map.of("userTask", ctx -> Map.of("key", String.valueOf(createUserTask(ctx.admin()))));
  }

  /** A running user task with one variable. */
  static long createUserTask(final CamundaClient admin) {
    final var processId = "drift-user-task-" + UUID.randomUUID();
    admin
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task")
                .zeebeUserTask()
                .endEvent()
                .done(),
            processId + ".bpmn")
        .send()
        .join();
    admin
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(Map.of("driftVariable", 1))
        .send()
        .join();
    // CREATED, not just searchable: a global task listener keeps the task in CREATING for a while.
    return TestHelper.waitForUserTask(
            admin, f -> f.bpmnProcessId(processId).state(UserTaskState.CREATED))
        .getUserTaskKey();
  }
}
