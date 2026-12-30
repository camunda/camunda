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
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;

/** Seeds for the user task, form, decision, document, resource and audit log recipes. */
final class ResourceSeeds {

  private ResourceSeeds() {}

  static Map<String, Seed> seeds() {
    return Map.of(
        "userTask", ctx -> Map.of("key", String.valueOf(createUserTask(ctx.admin()))),
        "assignedUserTask", ctx -> Map.of("key", String.valueOf(createAssignedUserTask(ctx))),
        "userTaskWithForm",
            ctx -> Map.of("key", String.valueOf(createUserTaskWithForm(ctx.admin()))),
        "form", ctx -> createForm(ctx.admin()),
        "decision", ctx -> createDecision(ctx.admin()),
        "decisionInstance", ctx -> createDecisionInstance(ctx.admin()),
        "document", ctx -> createDocument(ctx.admin()),
        "resource", ctx -> Map.of("key", createResource(ctx.admin())),
        "auditLog", ctx -> createAuditLog(ctx));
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

  /** A running user task, assigned to the admin. */
  private static long createAssignedUserTask(final DriftContext ctx) {
    final var userTaskKey = createUserTask(ctx.admin());
    ctx.admin().newAssignUserTaskCommand(userTaskKey).assignee(ctx.adminUsername()).send().join();
    return userTaskKey;
  }

  /** A running user task whose form is the deployed form from {@link #createForm}. */
  private static long createUserTaskWithForm(final CamundaClient admin) {
    final var formId = createForm(admin).get("id");
    final var processId = "drift-form-task-" + UUID.randomUUID();
    admin
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .userTask("task")
                .zeebeUserTask()
                .zeebeFormId(formId)
                .endEvent()
                .done(),
            processId + ".bpmn")
        .send()
        .join();
    admin.newCreateInstanceCommand().bpmnProcessId(processId).latestVersion().send().join();
    return TestHelper.waitForUserTask(
            admin, f -> f.bpmnProcessId(processId).state(UserTaskState.CREATED))
        .getUserTaskKey();
  }

  /** A deployed form with a unique id. Fields: key (form key) and id (form id). */
  private static Map<String, String> createForm(final CamundaClient admin) {
    final var formId = "drift_form_" + UUID.randomUUID().toString().replace("-", "_");
    final var json =
        """
        {
          "components": [
            {"label": "Text", "type": "textfield", "layout": {"row": "Row_1", "columns": null},
             "id": "Field_1", "key": "textfield_1"}
          ],
          "type": "default",
          "id": "%s",
          "executionPlatform": "Camunda Cloud",
          "executionPlatformVersion": "8.7.0",
          "exporter": {"name": "Camunda Modeler", "version": "5.38.1"},
          "schemaVersion": 19
        }
        """
            .formatted(formId);
    final var deployment =
        admin
            .newDeployResourceCommand()
            .addResourceStringUtf8(json, formId + ".form")
            .send()
            .join();
    return Map.of(
        "key", String.valueOf(deployment.getForm().getFirst().getFormKey()), "id", formId);
  }

  /**
   * A deployed copy of the DMN decision in the test resources, under a unique decision id. Fields:
   * key (decision definition key), id (decision id) and requirementsKey (decision requirements
   * key).
   */
  private static Map<String, String> createDecision(final CamundaClient admin) {
    final var decisionId = "drift_decision_" + UUID.randomUUID().toString().replace("-", "_");
    final var dmn =
        readClasspath("/decisions/decision_model.dmn").replace("decision_1", decisionId);
    final var decision =
        admin
            .newDeployResourceCommand()
            .addResourceStringUtf8(dmn, decisionId + ".dmn")
            .send()
            .join()
            .getDecisions()
            .getFirst();
    return Map.of(
        "key",
        String.valueOf(decision.getDecisionKey()),
        "id",
        decisionId,
        "requirementsKey",
        String.valueOf(decision.getDecisionRequirementsKey()));
  }

  /**
   * An evaluation of a fresh decision, waited for until the search sees it. Fields: key (the
   * decision evaluation instance key, {@code <evaluationKey>-1}) and evaluationKey.
   */
  private static Map<String, String> createDecisionInstance(final CamundaClient admin) {
    final var decision = createDecision(admin);
    final var evaluation =
        admin
            .newEvaluateDecisionCommand()
            .decisionKey(Long.parseLong(decision.get("key")))
            .variables("{}")
            .send()
            .join();
    final var decisionId = decision.get("id");
    Awaitility.await("the decision instance is searchable")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .until(
            () ->
                !admin
                    .newDecisionInstanceSearchRequest()
                    .filter(f -> f.decisionDefinitionId(decisionId))
                    .send()
                    .join()
                    .items()
                    .isEmpty());
    final var evaluationKey = evaluation.getDecisionEvaluationKey();
    return Map.of("key", evaluationKey + "-1", "evaluationKey", String.valueOf(evaluationKey));
  }

  /**
   * A small document. Fields: id (document id) and hash (content hash, which the document endpoints
   * require as a query parameter).
   */
  private static Map<String, String> createDocument(final CamundaClient admin) {
    final var document =
        admin
            .newCreateDocumentCommand()
            .content("drift document")
            .contentType("text/plain")
            .fileName("drift.txt")
            .send()
            .join();
    return Map.of("id", document.getDocumentId(), "hash", document.getContentHash());
  }

  /**
   * A deployed RPA resource: the content endpoint only serves RPA resources. Returns its resource
   * key.
   */
  private static String createResource(final CamundaClient admin) {
    final var deployment =
        admin.newDeployResourceCommand().addResourceFromClasspath("rpa/test-rpa.rpa").send().join();
    return String.valueOf(deployment.getResource().getFirst().getResourceKey());
  }

  /** An audit log entry, made by assigning a user task. Fields: key (audit log key). */
  private static Map<String, String> createAuditLog(final DriftContext ctx) {
    createAssignedUserTask(ctx);
    final var admin = ctx.admin();
    Awaitility.await("an audit log entry is searchable")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .ignoreExceptions()
        .until(() -> !admin.newAuditLogSearchRequest().send().join().items().isEmpty());
    return Map.of(
        "key", admin.newAuditLogSearchRequest().send().join().items().getFirst().getAuditLogKey());
  }

  private static String readClasspath(final String resource) {
    try (final InputStream in = ResourceSeeds.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
