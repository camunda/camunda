/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auth.requiredpermissions.seeds;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.search.enums.GlobalTaskListenerEventType;
import io.camunda.it.util.TestHelper;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;

/** Seeds for the element instance, variable, incident, job, message and global listener recipes. */
final class ExecutionSeeds {

  private static final String TASK_ID = "task";
  private static final String AD_HOC_ID = "adHoc";
  private static final String WAIT_ID = "wait";
  private static final String CORRELATION_KEY = "drift-key";
  private static final Duration ACTIVATION_TIMEOUT = Duration.ofMinutes(5);

  private ExecutionSeeds() {}

  static Map<String, Seed> seeds() {
    return Map.ofEntries(
        Map.entry("job", ctx -> activatedJob(ctx.admin())),
        Map.entry("inactiveJob", ctx -> inactiveJob(ctx.admin())),
        Map.entry("element", ctx -> serviceTaskElement(ctx.admin())),
        Map.entry("variable", ctx -> variable(ctx.admin())),
        Map.entry("incident", ctx -> incident(ctx.admin())),
        Map.entry("adHoc", ctx -> adHocSubProcess(ctx.admin())),
        Map.entry("listenerType", ctx -> listenerType(ctx.admin())),
        Map.entry("globalListener", ExecutionSeeds::globalListener),
        Map.entry("jobType", ctx -> failedJobType(ctx.admin())),
        Map.entry("messageSubscription", ctx -> messageSubscription(ctx.admin())),
        Map.entry("correlatedMessage", ctx -> correlatedMessage(ctx.admin())));
  }

  /**
   * Deploys a process with one service task of the given job type, starts it with one variable and
   * returns the process instance key.
   */
  private static long startServiceTask(final CamundaClient admin, final String jobType) {
    final var processId = "drift-service-task-" + UUID.randomUUID();
    admin
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(TASK_ID, t -> t.zeebeJobType(jobType))
                .endEvent()
                .done(),
            processId + ".bpmn")
        .send()
        .join();
    return admin
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(Map.of("driftVariable", 1))
        .send()
        .join()
        .getProcessInstanceKey();
  }

  /** Activates one job of the type, so that the job's key can be used by complete, fail, etc. */
  private static void activate(final CamundaClient admin, final String jobType) {
    admin
        .newActivateJobsCommand()
        .jobType(jobType)
        .maxJobsToActivate(1)
        .timeout(ACTIVATION_TIMEOUT)
        .send()
        .join();
  }

  /** A job that is activated, so complete, fail and throw-error can use it. */
  private static Map<String, String> activatedJob(final CamundaClient admin) {
    final var jobType = "drift-job-" + UUID.randomUUID();
    final var processInstanceKey = startServiceTask(admin, jobType);
    final var job = TestHelper.waitForJobs(admin, List.of(processInstanceKey)).getFirst();
    activate(admin, jobType);
    return Map.of(
        "key", String.valueOf(job.getJobKey()),
        "type", jobType,
        "processInstanceKey", String.valueOf(processInstanceKey));
  }

  /** A job that is not activated yet, so activation can take it. */
  private static Map<String, String> inactiveJob(final CamundaClient admin) {
    final var jobType = "drift-job-" + UUID.randomUUID();
    final var processInstanceKey = startServiceTask(admin, jobType);
    final var job = TestHelper.waitForJobs(admin, List.of(processInstanceKey)).getFirst();
    return Map.of(
        "key", String.valueOf(job.getJobKey()),
        "type", jobType,
        "processInstanceKey", String.valueOf(processInstanceKey));
  }

  /** The service task element instance of a running process instance. */
  private static Map<String, String> serviceTaskElement(final CamundaClient admin) {
    final var processInstanceKey = startServiceTask(admin, "drift-job-" + UUID.randomUUID());
    TestHelper.waitForElementInstances(
        admin, f -> f.elementId(TASK_ID).processInstanceKey(processInstanceKey), 1);
    final var elementInstanceKey =
        admin
            .newElementInstanceSearchRequest()
            .filter(f -> f.elementId(TASK_ID).processInstanceKey(processInstanceKey))
            .send()
            .join()
            .items()
            .getFirst()
            .getElementInstanceKey();
    return Map.of(
        "key", String.valueOf(elementInstanceKey),
        "processInstanceKey", String.valueOf(processInstanceKey));
  }

  /** A variable of a running process instance. */
  private static Map<String, String> variable(final CamundaClient admin) {
    final var processInstanceKey = startServiceTask(admin, "drift-job-" + UUID.randomUUID());
    Awaitility.await("should export the variable")
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .until(
            () ->
                !admin
                    .newVariableSearchRequest()
                    .filter(f -> f.processInstanceKey(processInstanceKey).name("driftVariable"))
                    .send()
                    .join()
                    .items()
                    .isEmpty());
    final var variableKey =
        admin
            .newVariableSearchRequest()
            .filter(f -> f.processInstanceKey(processInstanceKey).name("driftVariable"))
            .send()
            .join()
            .items()
            .getFirst()
            .getVariableKey();
    return Map.of(
        "key", String.valueOf(variableKey),
        "processInstanceKey", String.valueOf(processInstanceKey));
  }

  /** An open incident: the job of a running process instance failed without retries left. */
  private static Map<String, String> incident(final CamundaClient admin) {
    final var jobType = "drift-job-" + UUID.randomUUID();
    final var processInstanceKey = startServiceTask(admin, jobType);
    final var job = TestHelper.waitForJobs(admin, List.of(processInstanceKey)).getFirst();
    activate(admin, jobType);
    admin.newFailCommand(job.getJobKey()).retries(0).errorMessage("drift").send().join();
    Awaitility.await("should create the incident")
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .until(
            () ->
                !admin
                    .newIncidentSearchRequest()
                    .filter(f -> f.processInstanceKey(processInstanceKey))
                    .send()
                    .join()
                    .items()
                    .isEmpty());
    final var incidentKey =
        admin
            .newIncidentSearchRequest()
            .filter(f -> f.processInstanceKey(processInstanceKey))
            .send()
            .join()
            .items()
            .getFirst()
            .getIncidentKey();
    // Resolving an incident needs the job to have retries left, so give it one back.
    admin.newUpdateRetriesCommand(job.getJobKey()).retries(1).send().join();
    return Map.of(
        "key", String.valueOf(incidentKey),
        "processInstanceKey", String.valueOf(processInstanceKey));
  }

  /** The ad-hoc sub-process element instance of a running process instance. */
  private static Map<String, String> adHocSubProcess(final CamundaClient admin) {
    final var processId = "drift-ad-hoc-" + UUID.randomUUID();
    admin
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .adHocSubProcess(
                    AD_HOC_ID,
                    ahsp ->
                        ahsp.serviceTask(
                                "listUsers", t -> t.zeebeJobType("drift-job-" + UUID.randomUUID()))
                            .name("List users"))
                .endEvent("end")
                .done(),
            processId + ".bpmn")
        .send()
        .join();
    final var processInstanceKey =
        admin
            .newCreateInstanceCommand()
            .bpmnProcessId(processId)
            .latestVersion()
            .send()
            .join()
            .getProcessInstanceKey();
    TestHelper.waitForElementInstances(
        admin, f -> f.elementId(AD_HOC_ID).processInstanceKey(processInstanceKey), 1);
    final var elementInstanceKey =
        admin
            .newElementInstanceSearchRequest()
            .filter(f -> f.elementId(AD_HOC_ID).processInstanceKey(processInstanceKey))
            .send()
            .join()
            .items()
            .getFirst()
            .getElementInstanceKey();
    return Map.of("key", String.valueOf(elementInstanceKey));
  }

  /**
   * The job type every global task listener in the recipes uses, with a worker that completes its
   * jobs. A global listener applies to every user task created after it: without the worker, those
   * user tasks would stay in {@code CREATING} and other recipes would get 409.
   */
  private static Map<String, String> listenerType(final CamundaClient admin) {
    final var type = "drift-listener-type-" + UUID.randomUUID();
    admin
        .newWorker()
        .jobType(type)
        .handler((client, job) -> client.newCompleteCommand(job).send().join())
        .open();
    return Map.of("type", type);
  }

  /** A global task listener on every event, with the job type from {@link #listenerType}. */
  private static Map<String, String> globalListener(final DriftContext ctx) {
    final var id = "drift-listener-" + UUID.randomUUID();
    final var type = ctx.seed("listenerType", () -> listenerType(ctx.admin())).get("type");
    ctx.admin()
        .newCreateGlobalTaskListenerRequest()
        .id(id)
        .type(type)
        .eventTypes(GlobalTaskListenerEventType.ALL)
        .send()
        .join();
    TestHelper.waitForGlobalTaskListenerToBeIndexed(ctx.admin(), id);
    return Map.of("id", id, "type", type);
  }

  /** A job type that has a failed job, so the job statistics have something to show. */
  private static Map<String, String> failedJobType(final CamundaClient admin) {
    final var jobType = "drift-job-" + UUID.randomUUID();
    final var processInstanceKey = startServiceTask(admin, jobType);
    final var job = TestHelper.waitForJobs(admin, List.of(processInstanceKey)).getFirst();
    activate(admin, jobType);
    admin.newFailCommand(job.getJobKey()).retries(0).errorMessage("drift-error").send().join();
    return Map.of("type", jobType);
  }

  /** A process instance waiting for a message, with the subscription already open. */
  private static Map<String, String> messageSubscription(final CamundaClient admin) {
    final var name = "drift-message-" + UUID.randomUUID();
    final var processInstanceKey = startMessageWait(admin, name);
    awaitOpenSubscription(admin, processInstanceKey);
    return Map.of("name", name, "processInstanceKey", String.valueOf(processInstanceKey));
  }

  /** A process instance whose message subscription was correlated by a published message. */
  private static Map<String, String> correlatedMessage(final CamundaClient admin) {
    final var name = "drift-message-" + UUID.randomUUID();
    final var processInstanceKey = startMessageWait(admin, name);
    awaitOpenSubscription(admin, processInstanceKey);
    admin
        .newPublishMessageCommand()
        .messageName(name)
        .correlationKey(CORRELATION_KEY)
        .send()
        .join();
    Awaitility.await("should correlate the message")
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .until(
            () ->
                !admin
                    .newCorrelatedMessageSubscriptionSearchRequest()
                    .filter(f -> f.messageName(name))
                    .send()
                    .join()
                    .items()
                    .isEmpty());
    return Map.of("name", name, "processInstanceKey", String.valueOf(processInstanceKey));
  }

  /** Deploys a process that waits for a message with the given name and starts it. */
  private static long startMessageWait(final CamundaClient admin, final String name) {
    final var processId = "drift-message-process-" + UUID.randomUUID();
    admin
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .intermediateCatchEvent(
                    WAIT_ID, e -> e.message(m -> m.name(name).zeebeCorrelationKeyExpression("key")))
                .endEvent()
                .done(),
            processId + ".bpmn")
        .send()
        .join();
    return admin
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(Map.of("key", CORRELATION_KEY))
        .send()
        .join()
        .getProcessInstanceKey();
  }

  private static void awaitOpenSubscription(
      final CamundaClient admin, final long processInstanceKey) {
    Awaitility.await("should open the message subscription")
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions()
        .until(
            () ->
                !admin
                    .newMessageSubscriptionSearchRequest()
                    .filter(f -> f.processInstanceKey(processInstanceKey))
                    .send()
                    .join()
                    .items()
                    .isEmpty());
  }
}
