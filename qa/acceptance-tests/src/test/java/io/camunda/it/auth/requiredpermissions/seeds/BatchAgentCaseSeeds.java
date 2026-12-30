/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions.seeds;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.AgentInstanceHistoryContent;
import io.camunda.client.api.command.AgentInstanceHistoryItem;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.search.enums.AgentInstanceHistoryRole;
import io.camunda.it.util.TestHelper;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;

/** Seeds for the batch operation, AI agent and case recipes. */
final class BatchAgentCaseSeeds {

  private BatchAgentCaseSeeds() {}

  static Map<String, Seed> seeds() {
    return Map.of(
        "batch", ctx -> Map.of("key", createBatchOperation(ctx.admin())),
        "suspendedBatch", ctx -> Map.of("key", createSuspendedBatchOperation(ctx.admin())),
        "agentDefinition", ctx -> Map.of("key", createAgentDefinition(ctx.admin())),
        "agentJob", ctx -> createAgentJob(ctx.admin()),
        "agentInstance", ctx -> createAgentInstance(ctx.admin()),
        "case", ctx -> Map.of("key", createCaseInstance(ctx.admin())));
  }

  /** A process instance waiting at a user task, for a batch operation to act on. */
  private static long createWaitingProcessInstance(final CamundaClient admin) {
    final var processId = "drift-batch-" + UUID.randomUUID();
    TestHelper.deployProcessAndWaitForIt(
        admin,
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .userTask("task")
            .zeebeUserTask()
            .endEvent()
            .done(),
        processId + ".bpmn");
    return admin
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .send()
        .join()
        .getProcessInstanceKey();
  }

  /** A batch operation that cancels one waiting process instance. */
  private static String createBatchOperation(final CamundaClient admin) {
    final var processInstanceKey = createWaitingProcessInstance(admin);
    return admin
        .newCreateBatchOperationCommand()
        .processInstanceCancel()
        .filter(f -> f.processInstanceKey(processInstanceKey))
        .send()
        .join()
        .getBatchOperationKey();
  }

  /** A batch operation that is already suspended, so there is something to resume. */
  private static String createSuspendedBatchOperation(final CamundaClient admin) {
    final var batchOperationKey = createBatchOperation(admin);
    admin.newSuspendBatchOperationCommand(batchOperationKey).send().join();
    return batchOperationKey;
  }

  /** An AI agent process, deployed and indexed, so its agent definition can be read. */
  private static String createAgentDefinition(final CamundaClient admin) {
    final var processId = "drift-agent-definition-" + UUID.randomUUID();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .adHocSubProcess("agentElement", p -> p.task("agentTask"))
            .zeebeJobType("drift-agent-definition-job-" + processId)
            .zeebeAiAgentSubProcessDefinition()
            .endEvent()
            .done();
    final long processDefinitionKey =
        TestHelper.deployProcessAndWaitForIt(admin, model, processId + ".bpmn")
            .getProcessDefinitionKey();
    TestHelper.waitForAgentDefinitionsToBeIndexed(
        admin, f -> f.processDefinitionKey(processDefinitionKey), 1);
    return String.valueOf(
        admin
            .newAgentDefinitionSearchRequest()
            .filter(f -> f.processDefinitionKey(processDefinitionKey))
            .execute()
            .items()
            .getFirst()
            .getAgentDefinitionKey());
  }

  /** An agent job, activated with a lease, that has no agent instance yet. */
  private static Map<String, String> createAgentJob(final CamundaClient admin) {
    final var processId = "drift-agent-" + UUID.randomUUID();
    final var jobType = "drift-agent-job-" + UUID.randomUUID();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .adHocSubProcess("agentElement", p -> p.task("agentTask"))
            .zeebeJobType(jobType)
            .zeebeAiAgentSubProcessDefinition()
            .endEvent()
            .done();
    TestHelper.deployProcessAndWaitForIt(admin, model, processId + ".bpmn");
    final long processInstanceKey =
        admin
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .send()
            .join()
            .getProcessInstanceKey();
    TestHelper.waitForElementInstances(
        admin, f -> f.elementId("agentElement").processInstanceKey(processInstanceKey), 1);
    final long elementInstanceKey =
        admin
            .newElementInstanceSearchRequest()
            .filter(f -> f.elementId("agentElement").processInstanceKey(processInstanceKey))
            .execute()
            .items()
            .getFirst()
            .getElementInstanceKey();
    final ActivatedJob job =
        Awaitility.await("agent job should be activatable")
            .until(
                () ->
                    admin
                        .newActivateJobsCommand()
                        .jobType(jobType)
                        .maxJobsToActivate(1)
                        .timeout(Duration.ofMinutes(5))
                        .withLease(true)
                        .send()
                        .join()
                        .getJobs(),
                jobs -> !jobs.isEmpty())
            .getFirst();
    return Map.of(
        "elementInstanceKey",
        String.valueOf(elementInstanceKey),
        "jobKey",
        String.valueOf(job.getKey()),
        "jobLeaseToken",
        job.getJobLeaseToken());
  }

  /** An agent instance, created from a fresh agent job, with its job's lease. */
  private static Map<String, String> createAgentInstance(final CamundaClient admin) {
    final var job = createAgentJob(admin);
    final long agentInstanceKey =
        admin
            .newCreateAgentInstanceCommand()
            .elementInstanceKey(Long.parseLong(job.get("elementInstanceKey")))
            .jobKey(Long.parseLong(job.get("jobKey")))
            .jobLeaseToken(job.get("jobLeaseToken"))
            .history(List.of(configurationHistoryItem()))
            .execute()
            .getAgentInstanceKey();
    return Map.of(
        "key",
        String.valueOf(agentInstanceKey),
        "elementInstanceKey",
        job.get("elementInstanceKey"),
        "jobKey",
        job.get("jobKey"),
        "jobLeaseToken",
        job.get("jobLeaseToken"));
  }

  private static AgentInstanceHistoryItem configurationHistoryItem() {
    return new AgentInstanceHistoryItem()
        .historyItemId(UUID.randomUUID().toString())
        .loopIteration(1)
        .role(AgentInstanceHistoryRole.CONFIGURATION)
        .content(List.of(AgentInstanceHistoryContent.text("configuration")))
        .producedAt(OffsetDateTime.now())
        .model("gpt-4o")
        .provider("openai")
        .systemPrompt(List.of(AgentInstanceHistoryContent.text("You are a helpful assistant.")));
  }

  /** A case instance of a case process with one stage. */
  private static String createCaseInstance(final CamundaClient admin) {
    final var processId = "drift-case-" + UUID.randomUUID();
    final var model =
        Bpmn.createExecutableProcess(processId)
            .zeebeCase("=caseTitle")
            .startEvent()
            .subProcess(
                "stage",
                stage ->
                    stage
                        .zeebeStage()
                        .embeddedSubProcess()
                        .startEvent()
                        .userTask("wait")
                        .endEvent())
            .endEvent()
            .done();
    TestHelper.deployProcessAndWaitForIt(admin, model, processId + ".bpmn");
    admin
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(Map.of("caseTitle", "Case of " + processId))
        .send()
        .join();
    return String.valueOf(
        Awaitility.await("case should be searchable")
            .until(
                () ->
                    admin
                        .newCaseSearchRequest()
                        .filter(f -> f.processDefinitionId(processId))
                        .execute()
                        .items(),
                items -> !items.isEmpty())
            .getFirst()
            .getCaseKey());
  }
}
