/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.resource;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.security.api.model.config.initialization.ConfiguredTenant;
import io.camunda.security.api.model.config.initialization.ConfiguredUser;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

public class ProcessDeletionDrainingElsewhereMultiTenancyTest {

  private static final int PARTITION_COUNT = 3;
  private static final int INSTANCE_PARTITION = 2;
  private static final String JOB_TYPE = "task";
  private static final String USER_A = UUID.randomUUID().toString();
  private static final String USER_B = UUID.randomUUID().toString();
  private static final String TENANT_A = Strings.newRandomValidTenantId();
  private static final String TENANT_B = Strings.newRandomValidTenantId();

  @Rule
  public final EngineRule engine =
      EngineRule.multiplePartition(PARTITION_COUNT)
          .withIdentitySetup()
          .withMultiTenancyChecksEnabled(true)
          .withSecurityConfig(
              cfg ->
                  cfg.getInitialization()
                      .setUsers(
                          List.of(
                              new ConfiguredUser(USER_A, "password", "name", "email"),
                              new ConfiguredUser(USER_B, "password", "name", "email"))))
          .withSecurityConfig(
              cfg -> {
                final var defaultRoles = new HashMap<>(cfg.getInitialization().getDefaultRoles());
                defaultRoles.put("admin", Map.of("users", List.of(USER_A, USER_B)));
                cfg.getInitialization().setDefaultRoles(defaultRoles);
              })
          .withSecurityConfig(
              cfg ->
                  cfg.getInitialization()
                      .setTenants(
                          List.of(
                              tenantWithUser(TENANT_A, USER_A), tenantWithUser(TENANT_B, USER_B))));

  @Rule public final TestWatcher recordingExporterTestWatcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldNotFindDefinitionDrainingElsewhereForAnotherTenant() {
    // given - a definition of tenant A draining only on the instance's partition, already gone on
    // the deployment partition
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey =
        engine
            .deployment()
            .withXmlResource(
                "process.bpmn",
                Bpmn.createExecutableProcess(processId)
                    .startEvent()
                    .serviceTask("task", t -> t.zeebeJobType(JOB_TYPE))
                    .endEvent()
                    .done())
            .withTenantId(TENANT_A)
            .deploy(USER_A)
            .getValue()
            .getProcessesMetadata()
            .getFirst()
            .getProcessDefinitionKey();
    final long instanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(processId)
            .withTenantId(TENANT_A)
            .onPartition(INSTANCE_PARTITION)
            .create(USER_A);
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(instanceKey)
        .withType(JOB_TYPE)
        .await();
    engine
        .resourceDeletion()
        .withResourceKey(processDefinitionKey)
        .withAuthorizedTenantIds(TENANT_A)
        .delete(USER_A);
    RecordingExporter.processRecords()
        .withIntent(ProcessIntent.DELETED)
        .withProcessDefinitionKey(processDefinitionKey)
        .withPartitionId(1)
        .await();
    RecordingExporter.commandDistributionRecords(CommandDistributionIntent.ACKNOWLEDGED)
        .withDistributionValueType(ValueType.RESOURCE_DELETION)
        .filter(
            ack ->
                ack.getValue().getPartitionId() == INSTANCE_PARTITION
                    && ack.getValue().isCompletionDeferred())
        .await();

    // when - a caller of another tenant repeats the deletion
    final var rejection =
        engine
            .resourceDeletion()
            .withResourceKey(processDefinitionKey)
            .withAuthorizedTenantIds(TENANT_B)
            .expectRejection()
            .delete(USER_B);

    // then - the draining definition is not revealed to that tenant
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.NOT_FOUND);
  }

  private static ConfiguredTenant tenantWithUser(final String tenantId, final String username) {
    return new ConfiguredTenant(
        tenantId, tenantId, "", List.of(username), List.of(), List.of(), List.of(), List.of());
  }
}
