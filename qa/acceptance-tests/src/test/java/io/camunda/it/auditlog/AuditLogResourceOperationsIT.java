/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.auditlog;

import static io.camunda.it.auditlog.AuditLogUtils.DEFAULT_USERNAME;
import static io.camunda.it.auditlog.AuditLogUtils.TENANT_A;
import static io.camunda.it.util.TestHelper.waitForDecisionInstanceCount;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.ProblemException;
import io.camunda.client.api.response.Process;
import io.camunda.client.api.search.enums.AuditLogActorTypeEnum;
import io.camunda.client.api.search.enums.AuditLogCategoryEnum;
import io.camunda.client.api.search.enums.AuditLogEntityTypeEnum;
import io.camunda.client.api.search.enums.AuditLogOperationTypeEnum;
import io.camunda.client.api.search.enums.AuditLogResultEnum;
import io.camunda.client.api.search.response.AuditLogResult;
import io.camunda.qa.util.auth.Authenticated;
import io.camunda.qa.util.multidb.CamundaMultiDBExtension;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.qa.util.multidb.MultiDbTestApplication;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.util.List;
import java.util.Objects;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Acceptance tests for audit log entries related to resource operations. This test class verifies
 * that audit log entities for resource-related operations (process, decision, decision
 * requirements, form, and RPA resources) are correctly created and searchable through the audit log
 * search REST API endpoint using the Camunda Client.
 */
@MultiDbTest
public class AuditLogResourceOperationsIT {

  @MultiDbTestApplication
  static final TestStandaloneBroker BROKER =
      new TestStandaloneBroker()
          .withBasicAuth()
          .withMultiTenancyEnabled()
          .withAuthorizationsEnabled()
          .withAuthenticatedAccess();

  private static final String PROCESS_ID = "auditLogTestProcess";
  private static final BpmnModelInstance SIMPLE_PROCESS =
      Bpmn.createExecutableProcess(PROCESS_ID)
          .startEvent()
          .serviceTask("task", t -> t.zeebeJobType("testTask"))
          .endEvent()
          .done();

  private static CamundaClient adminClient;
  private static AuditLogUtils utils;

  @BeforeAll
  static void setup() {
    utils = new AuditLogUtils(adminClient).init();
  }

  // ========================================================================================
  // Process Create/Delete Tests
  // ========================================================================================

  @Test
  void shouldTrackProcessCreate(@Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // when - deploy a process
    final var deployment =
        client
            .newDeployResourceCommand()
            .addProcessModel(SIMPLE_PROCESS, "process-create-test.bpmn")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var processDefinitionKey = deployment.getProcesses().getFirst().getProcessDefinitionKey();

    // then - wait for audit log entry and verify
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.CREATE,
            String.valueOf(processDefinitionKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(processDefinitionKey));
    assertResourceAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(processDefinitionKey),
        deployment.getProcesses().getFirst().getResourceName());
  }

  @Test
  void shouldTrackProcessDelete(@Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - deploy a process
    final var deployment =
        client
            .newDeployResourceCommand()
            .addProcessModel(SIMPLE_PROCESS, "process-delete-test.bpmn")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var processDefinitionKey = deployment.getProcesses().getFirst().getProcessDefinitionKey();

    awaitAuditLogEntry(
        client,
        AuditLogEntityTypeEnum.RESOURCE,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(processDefinitionKey));

    // when - delete the process
    client.newDeleteResourceCommand(processDefinitionKey).send().join();

    // then - wait for audit log entry and verify
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.DELETE,
            String.valueOf(processDefinitionKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(processDefinitionKey));
    assertResourceAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.DELETE,
        String.valueOf(processDefinitionKey),
        deployment.getProcesses().getFirst().getResourceName());
  }

  // ========================================================================================
  // Decision Create/Delete Tests
  // ========================================================================================

  @Test
  void shouldTrackDecisionCreate(@Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // when - deploy a decision
    final var deployment =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("decisions/decision_model.dmn")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var decisionKey = deployment.getDecisions().getFirst().getDecisionKey();

    // then - wait for audit log entry and verify
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.DECISION,
            AuditLogOperationTypeEnum.CREATE,
            String.valueOf(decisionKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(decisionKey));
    assertDecisionAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(decisionKey),
        deployment.getDecisions().getFirst().getDmnDecisionName());
  }

  @Test
  void shouldTrackDecisionDelete(@Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - deploy a decision
    final var deployment =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("decisions/decision_model_1.dmn")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var decisionRequirementsKey =
        deployment.getDecisionRequirements().getFirst().getDecisionRequirementsKey();
    final var decisionKey = deployment.getDecisions().getFirst().getDecisionKey();

    awaitAuditLogEntry(
        client,
        AuditLogEntityTypeEnum.DECISION,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(decisionKey));

    // when - delete the decision requirements (which deletes associated decisions)
    client.newDeleteResourceCommand(decisionRequirementsKey).send().join();

    // then - wait for audit log entry and verify
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.DECISION,
            AuditLogOperationTypeEnum.DELETE,
            String.valueOf(decisionKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(decisionKey));
    assertDecisionAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.DELETE,
        String.valueOf(decisionKey),
        deployment.getDecisions().getFirst().getDmnDecisionName());
  }

  // ========================================================================================
  // Decision Requirements Create/Delete Tests
  // ========================================================================================

  @Test
  void shouldTrackDecisionRequirementsCreate(
      @Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // when - deploy a decision (also deploys decision requirements)
    final var deployment =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("decisions/decision_model.dmn")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var decisionRequirementsKey =
        deployment.getDecisionRequirements().getFirst().getDecisionRequirementsKey();

    // then - wait for audit log entry and verify (decision requirements map to RESOURCE entity)
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.CREATE,
            String.valueOf(decisionRequirementsKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(decisionRequirementsKey));
    assertResourceAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(decisionRequirementsKey),
        deployment.getDecisionRequirements().getFirst().getResourceName());
  }

  @Test
  void shouldTrackDecisionRequirementsDelete(
      @Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - deploy a decision (also deploys decision requirements)
    final var deployment =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("decisions/decision_model_1_v2.dmn")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var decisionRequirementsKey =
        deployment.getDecisionRequirements().getFirst().getDecisionRequirementsKey();

    awaitAuditLogEntry(
        client,
        AuditLogEntityTypeEnum.RESOURCE,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(decisionRequirementsKey));

    // when - delete the decision requirements
    client.newDeleteResourceCommand(decisionRequirementsKey).send().join();

    // then - wait for audit log entry and verify (decision requirements map to RESOURCE entity)
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.DELETE,
            String.valueOf(decisionRequirementsKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(decisionRequirementsKey));
    assertResourceAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.DELETE,
        String.valueOf(decisionRequirementsKey),
        deployment.getDecisionRequirements().getFirst().getResourceName());
  }

  // ========================================================================================
  // Form Create/Delete Tests
  // ========================================================================================

  @Test
  void shouldTrackFormCreate(@Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // when - deploy a form
    final var deployment =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("form/form.form")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var formKey = deployment.getForm().getFirst().getFormKey();

    // then - wait for audit log entry and verify (forms map to RESOURCE entity)
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.CREATE,
            String.valueOf(formKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(formKey));
    assertResourceAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(formKey),
        deployment.getForm().getFirst().getResourceName());
  }

  @Test
  void shouldTrackFormDelete(@Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - deploy a form
    final var deployment =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("form/form_v2.form")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var formKey = deployment.getForm().getFirst().getFormKey();

    awaitAuditLogEntry(
        client,
        AuditLogEntityTypeEnum.RESOURCE,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(formKey));

    // when - delete the form
    client.newDeleteResourceCommand(formKey).send().join();

    // then - wait for audit log entry and verify (forms map to RESOURCE entity)
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.DELETE,
            String.valueOf(formKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(formKey));
    assertResourceAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.DELETE,
        String.valueOf(formKey),
        deployment.getForm().getFirst().getResourceName());
  }

  // ========================================================================================
  // RPA Resource Create/Delete Tests
  // ========================================================================================

  @Test
  void shouldTrackRpaResourceCreate(@Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // when - deploy an RPA resource
    final var deployment =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("rpa/test-rpa.rpa")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var resourceKey = deployment.getResource().getFirst().getResourceKey();

    // then - wait for audit log entry and verify (RPA resources map to RESOURCE entity)
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.CREATE,
            String.valueOf(resourceKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(resourceKey));
    assertResourceAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(resourceKey),
        deployment.getResource().getFirst().getResourceName());
  }

  @Test
  void shouldTrackRpaResourceDelete(@Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - deploy an RPA resource
    final var deployment =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("rpa/test-rpa.rpa")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var resourceKey = deployment.getResource().getFirst().getResourceKey();

    awaitAuditLogEntry(
        client,
        AuditLogEntityTypeEnum.RESOURCE,
        AuditLogOperationTypeEnum.CREATE,
        String.valueOf(resourceKey));

    // when - delete the RPA resource
    client.newDeleteResourceCommand(resourceKey).send().join();

    // then - wait for audit log entry and verify (RPA resources map to RESOURCE entity)
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.DELETE,
            String.valueOf(resourceKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(resourceKey));
    assertResourceAuditLog(
        auditLog,
        AuditLogOperationTypeEnum.DELETE,
        String.valueOf(resourceKey),
        deployment.getResource().getFirst().getResourceName());
  }

  // ========================================================================================
  // History Deletion Tests
  // ========================================================================================

  @Test
  void shouldTrackProcessInstanceHistoryDeletion(
      @Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - a canceled process instance (history deletion requires a finished instance; the
    // process waits on a service task with no worker, so it is canceled rather than completed)
    client
        .newDeployResourceCommand()
        .addProcessModel(SIMPLE_PROCESS, "pi-delete-test.bpmn")
        .tenantId(TENANT_A)
        .send()
        .join();

    final var processInstance =
        client
            .newCreateInstanceCommand()
            .bpmnProcessId(PROCESS_ID)
            .latestVersion()
            .tenantId(TENANT_A)
            .send()
            .join();

    final var processInstanceKey = processInstance.getProcessInstanceKey();

    client.newCancelInstanceCommand(processInstanceKey).send().join();

    // wait for the process instance to reach a terminal state in secondary storage
    Awaitility.await("Process instance terminated")
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .until(
            () ->
                client
                    .newProcessInstanceSearchRequest()
                    .filter(f -> f.processInstanceKey(processInstanceKey))
                    .send()
                    .join()
                    .items()
                    .stream()
                    .anyMatch(
                        pi ->
                            pi.getProcessInstanceKey() == processInstanceKey
                                && pi.getState()
                                    .equals(
                                        io.camunda.client.api.search.enums.ProcessInstanceState
                                            .TERMINATED)));

    // when - delete the process instance history
    client.newDeleteProcessInstanceCommand(processInstanceKey).send().join();

    // then - wait for audit log entry for the history deletion
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.PROCESS_INSTANCE,
            AuditLogOperationTypeEnum.DELETE,
            String.valueOf(processInstanceKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(processInstanceKey));
    assertThat(auditLog.getEntityKey()).isEqualTo(String.valueOf(processInstanceKey));
    assertThat(auditLog.getEntityType()).isEqualTo(AuditLogEntityTypeEnum.PROCESS_INSTANCE);
    assertThat(auditLog.getOperationType()).isEqualTo(AuditLogOperationTypeEnum.DELETE);
    assertThat(auditLog.getEntityDescription()).isEqualTo("PROCESS_INSTANCE");
    assertThat(auditLog.getProcessDefinitionId()).isEqualTo(PROCESS_ID);
    assertThat(auditLog.getResult()).isEqualTo(AuditLogResultEnum.SUCCESS);
    assertThat(auditLog.getTenantId()).isEqualTo(TENANT_A);
  }

  @Test
  void shouldTrackDecisionInstanceHistoryDeletion(
      @Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - a decision instance
    final var deployment =
        client
            .newDeployResourceCommand()
            .addResourceFromClasspath("decisions/decision_model_1.dmn")
            .tenantId(TENANT_A)
            .send()
            .join();

    final var decisionId = deployment.getDecisions().getFirst().getDmnDecisionId();

    final var decisionEvaluation =
        client
            .newEvaluateDecisionCommand()
            .decisionId(decisionId)
            .tenantId(TENANT_A)
            .variables("{\"input1\": \"A\"}")
            .send()
            .join();

    final var decisionEvaluationKey = decisionEvaluation.getDecisionEvaluationKey();

    // wait for the decision instance to be indexed in secondary storage before deleting;
    // the delete API requires the instance to exist in secondary storage (eventual consistency)
    waitForDecisionInstanceCount(client, f -> f.decisionInstanceKey(decisionEvaluationKey), 1);

    // when - delete the decision instance history
    client.newDeleteDecisionInstanceCommand(decisionEvaluationKey).send().join();

    // then - wait for audit log entry for the history deletion
    final var auditLogItems =
        awaitAuditLogEntry(
            client,
            AuditLogEntityTypeEnum.DECISION,
            AuditLogOperationTypeEnum.DELETE,
            String.valueOf(decisionEvaluationKey));

    assertThat(auditLogItems).isNotEmpty();
    final var auditLog = findByEntityKey(auditLogItems, String.valueOf(decisionEvaluationKey));
    assertThat(auditLog.getEntityKey()).isEqualTo(String.valueOf(decisionEvaluationKey));
    assertThat(auditLog.getEntityType()).isEqualTo(AuditLogEntityTypeEnum.DECISION);
    assertThat(auditLog.getOperationType()).isEqualTo(AuditLogOperationTypeEnum.DELETE);
    assertThat(auditLog.getEntityDescription()).isEqualTo("DECISION_INSTANCE");
    assertThat(auditLog.getResult()).isEqualTo(AuditLogResultEnum.SUCCESS);
    assertThat(auditLog.getTenantId()).isEqualTo(TENANT_A);
  }

  @Test
  void shouldTrackProcessDefinitionSuspension(
      @Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - deploy two versions of a process
    final var processId = "process-definition-suspend-test";
    final var firstVersion = deployProcessVersion(client, processId, "first");
    final var secondVersion = deployProcessVersion(client, processId, "second");

    // when - suspend all versions of the process
    client
        .newSuspendProcessDefinitionCommand()
        .processDefinitionId(processId)
        .tenantId(TENANT_A)
        .send()
        .join();

    // then - one audit log entry per suspended version
    for (final var version : List.of(firstVersion, secondVersion)) {
      final var processDefinitionKey = String.valueOf(version.getProcessDefinitionKey());
      final var auditLogItems =
          awaitAuditLogEntry(
              client,
              AuditLogEntityTypeEnum.RESOURCE,
              AuditLogOperationTypeEnum.SUSPEND,
              processDefinitionKey);

      assertThat(auditLogItems).hasSize(1);
      assertResourceAuditLog(
          auditLogItems.getFirst(),
          AuditLogOperationTypeEnum.SUSPEND,
          processDefinitionKey,
          version.getResourceName());
    }

    // then - one audit log entry for the request, addressed by the BPMN process ID
    final var requestItems =
        awaitAuditLogEntry(
            client, AuditLogEntityTypeEnum.RESOURCE, AuditLogOperationTypeEnum.SUSPEND, processId);
    assertThat(requestItems).hasSize(1);
    assertCommonAuditLogFields(
        requestItems.getFirst(),
        AuditLogEntityTypeEnum.RESOURCE,
        AuditLogOperationTypeEnum.SUSPEND);
    assertThat(requestItems.getFirst().getEntityDescription()).isNull();
    assertThat(requestItems.getFirst().getBatchOperationKey()).isNull();
  }

  @Test
  void shouldTrackProcessDefinitionResumption(
      @Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - deploy and suspend a process
    final var process = deployProcessVersion(client, "process-definition-resume-test", "suspended");
    final var processDefinitionKey = process.getProcessDefinitionKey();
    client
        .newSuspendProcessDefinitionCommand()
        .processDefinitionKey(processDefinitionKey)
        .send()
        .join();

    // when - resume the process
    client
        .newResumeProcessDefinitionCommand()
        .processDefinitionKey(processDefinitionKey)
        .send()
        .join();

    // then - one entry for the resumed version and one for the request, both under its key
    final var auditLogItems =
        awaitAuditLogEntries(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.RESUME,
            String.valueOf(processDefinitionKey),
            2);

    assertThat(auditLogItems).hasSize(2);
    final var versionEntry =
        auditLogItems.stream()
            .filter(al -> al.getEntityDescription() != null)
            .findFirst()
            .orElseThrow();
    assertResourceAuditLog(
        versionEntry,
        AuditLogOperationTypeEnum.RESUME,
        String.valueOf(processDefinitionKey),
        process.getResourceName());
    final var requestEntry =
        auditLogItems.stream()
            .filter(al -> al.getEntityDescription() == null)
            .findFirst()
            .orElseThrow();
    assertCommonAuditLogFields(
        requestEntry, AuditLogEntityTypeEnum.RESOURCE, AuditLogOperationTypeEnum.RESUME);
    assertThat(requestEntry.getProcessDefinitionKey())
        .isEqualTo(String.valueOf(processDefinitionKey));
    assertThat(requestEntry.getProcessDefinitionId()).isEqualTo("process-definition-resume-test");
  }

  @Test
  void shouldTrackProcessDefinitionSuspensionRequestThatChangesNoVersion(
      @Authenticated(DEFAULT_USERNAME) final CamundaClient client) {
    // given - a suspended process with a running instance
    final var processId = "process-definition-suspend-again-test";
    final var process = deployProcessVersion(client, processId, "running");
    final var processDefinitionKey = String.valueOf(process.getProcessDefinitionKey());
    client
        .newCreateInstanceCommand()
        .processDefinitionKey(process.getProcessDefinitionKey())
        .tenantId(TENANT_A)
        .send()
        .join();
    client
        .newSuspendProcessDefinitionCommand()
        .processDefinitionId(processId)
        .tenantId(TENANT_A)
        .send()
        .join();

    // when - suspend its version again, now including its process instances
    final var response =
        client
            .newSuspendProcessDefinitionCommand()
            .processDefinitionId(processId)
            .version(process.getVersion())
            .tenantId(TENANT_A)
            .includeProcessInstances(true)
            .send()
            .join();

    // then - the second request is audited under the key of the version it addressed, with the
    // batch operation that suspends the instances
    final var items =
        awaitAuditLogEntries(
            client,
            AuditLogEntityTypeEnum.RESOURCE,
            AuditLogOperationTypeEnum.SUSPEND,
            processDefinitionKey,
            2);
    assertThat(items).hasSize(2);
    final var secondRequest =
        items.stream().filter(al -> al.getBatchOperationKey() != null).findFirst().orElseThrow();
    assertCommonAuditLogFields(
        secondRequest, AuditLogEntityTypeEnum.RESOURCE, AuditLogOperationTypeEnum.SUSPEND);
    assertThat(secondRequest.getProcessDefinitionKey()).isEqualTo(processDefinitionKey);
    assertThat(secondRequest.getProcessDefinitionId()).isEqualTo(processId);
    assertThat(secondRequest.getBatchOperationKey()).isEqualTo(response.getBatchOperationKey());

    // and the version, suspended only by the first request, keeps its single entry
    assertThat(items).filteredOn(al -> al.getEntityDescription() != null).hasSize(1);
  }

  // ========================================================================================
  // Helper Methods
  // ========================================================================================

  /**
   * Asserts common audit log fields that are present in all resource audit logs.
   *
   * @param auditLog the audit log to verify
   * @param entityType the expected entity type
   * @param operationType the expected operation type
   */
  private void assertCommonAuditLogFields(
      final AuditLogResult auditLog,
      final AuditLogEntityTypeEnum entityType,
      final AuditLogOperationTypeEnum operationType) {
    assertThat(auditLog.getEntityType()).isEqualTo(entityType);
    assertThat(auditLog.getOperationType()).isEqualTo(operationType);
    assertThat(auditLog.getResult()).isEqualTo(AuditLogResultEnum.SUCCESS);
    assertThat(auditLog.getTenantId()).isEqualTo(TENANT_A);
    assertThat(auditLog.getCategory()).isEqualTo(AuditLogCategoryEnum.DEPLOYED_RESOURCES);
    assertThat(auditLog.getActorId()).isEqualTo(DEFAULT_USERNAME);
    assertThat(auditLog.getActorType()).isEqualTo(AuditLogActorTypeEnum.USER);
    assertThat(auditLog.getTimestamp()).isNotNull();
    assertThat(auditLog.getAuditLogKey()).isNotNull();
  }

  /**
   * Asserts audit log fields for resource operations (process, decision requirements, forms).
   *
   * @param auditLog the audit log to verify
   * @param operationType the expected operation type (CREATE or DELETE)
   * @param resourceKey the expected resource key
   */
  private void assertResourceAuditLog(
      final AuditLogResult auditLog,
      final AuditLogOperationTypeEnum operationType,
      final String resourceKey,
      final String resourceName) {
    assertCommonAuditLogFields(auditLog, AuditLogEntityTypeEnum.RESOURCE, operationType);
    assertThat(auditLog.getEntityKey()).isEqualTo(resourceKey);
    assertThat(auditLog.getEntityDescription()).isEqualTo(resourceName);
  }

  /**
   * Asserts audit log fields for decision operations.
   *
   * @param auditLog the audit log to verify
   * @param operationType the expected operation type (CREATE or DELETE)
   * @param decisionKey the expected decision key
   */
  private void assertDecisionAuditLog(
      final AuditLogResult auditLog,
      final AuditLogOperationTypeEnum operationType,
      final String decisionKey,
      final String decisionName) {
    assertCommonAuditLogFields(auditLog, AuditLogEntityTypeEnum.DECISION, operationType);
    assertThat(auditLog.getEntityKey()).isEqualTo(decisionKey);
    assertThat(auditLog.getEntityDescription()).isEqualTo(decisionName);
  }

  /**
   * Asserts the related entity information in the audit log.
   *
   * @param auditLog the audit log entry
   * @param relatedEntityKey the expected related entity key
   * @param relatedEntityType the expected related entity type
   */
  private void assertRelatedEntity(
      final AuditLogResult auditLog,
      final String relatedEntityKey,
      final AuditLogEntityTypeEnum relatedEntityType) {
    assertThat(auditLog.getRelatedEntityKey()).isEqualTo(relatedEntityKey);
    assertThat(auditLog.getRelatedEntityType()).isEqualTo(relatedEntityType);
  }

  private List<AuditLogResult> awaitAuditLogEntry(
      final CamundaClient client,
      final AuditLogEntityTypeEnum entityType,
      final AuditLogOperationTypeEnum operationType,
      final String entityKey) {
    return Awaitility.await("Audit log entry is created")
        .ignoreExceptionsInstanceOf(ProblemException.class)
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .until(
            () -> {
              final var auditLogItems =
                  client
                      .newAuditLogSearchRequest()
                      .filter(f -> f.entityType(entityType).operationType(operationType))
                      .send()
                      .join();
              if (entityKey != null) {
                final var filteredItems =
                    auditLogItems.items().stream()
                        .filter(al -> entityKey.equals(al.getEntityKey()))
                        .toList();
                return !filteredItems.isEmpty() ? filteredItems : null;
              } else {
                return !auditLogItems.items().isEmpty() ? auditLogItems.items() : null;
              }
            },
            Objects::nonNull);
  }

  private List<AuditLogResult> awaitAuditLogEntries(
      final CamundaClient client,
      final AuditLogEntityTypeEnum entityType,
      final AuditLogOperationTypeEnum operationType,
      final String entityKey,
      final int expectedCount) {
    return Awaitility.await("Audit log entries are created")
        .ignoreExceptionsInstanceOf(ProblemException.class)
        .atMost(CamundaMultiDBExtension.TIMEOUT_DATA_AVAILABILITY)
        .until(
            () ->
                client
                    .newAuditLogSearchRequest()
                    .filter(
                        f ->
                            f.entityType(entityType)
                                .operationType(operationType)
                                .entityKey(entityKey))
                    .send()
                    .join()
                    .items(),
            items -> items.size() >= expectedCount);
  }

  private Process deployProcessVersion(
      final CamundaClient client, final String processId, final String taskId) {
    return client
        .newDeployResourceCommand()
        .addProcessModel(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(taskId, t -> t.zeebeJobType("testTask"))
                .endEvent()
                .done(),
            processId + ".bpmn")
        .tenantId(TENANT_A)
        .send()
        .join()
        .getProcesses()
        .getFirst();
  }

  private AuditLogResult findByEntityKey(
      final List<AuditLogResult> auditLogs, final String entityKey) {
    return auditLogs.stream()
        .filter(al -> entityKey.equals(al.getEntityKey()))
        .findFirst()
        .orElseThrow(() -> new AssertionError("No audit log found with entity key: " + entityKey));
  }
}
