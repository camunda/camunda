/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processdefinition;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.security.api.model.config.initialization.ConfiguredUser;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.EngineRule.ResetRecordingExporterMode;
import io.camunda.zeebe.engine.util.EngineRule.ResetRecordingExporterTestWatcherMode;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.Assertions;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.BatchOperationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.value.AuthorizationOwnerType;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceMatcher;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionRecordValue;
import io.camunda.zeebe.protocol.record.value.UserRecordValue;
import io.camunda.zeebe.protocol.record.value.deployment.ProcessMetadataValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.Rule;
import org.junit.Test;

/**
 * Suspending the instances together with the definition needs the permissions to suspend them and
 * to create the batch operation, checked before anything changes: the batch itself runs without the
 * caller's permissions.
 */
public class ProcessDefinitionSuspensionIncludeProcessInstancesAuthorizationTest {

  private static final ConfiguredUser DEFAULT_USER =
      new ConfiguredUser(
          UUID.randomUUID().toString(),
          UUID.randomUUID().toString(),
          UUID.randomUUID().toString(),
          UUID.randomUUID().toString());

  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withResetRecordingExporterTestWatcherMode(
              ResetRecordingExporterTestWatcherMode.BEFORE_ALL_TESTS_AND_AFTER_EACH_TEST)
          .withIdentitySetup(ResetRecordingExporterMode.NO_RESET_AFTER_IDENTITY_SETUP)
          .withAuthorizationsEnabled(true)
          .withSecurityConfig(cfg -> cfg.getInitialization().setUsers(List.of(DEFAULT_USER)))
          .withSecurityConfig(
              cfg -> {
                final var defaultRoles = new HashMap<>(cfg.getInitialization().getDefaultRoles());
                defaultRoles.put("admin", Map.of("users", List.of(DEFAULT_USER.getUsername())));
                cfg.getInitialization().setDefaultRoles(defaultRoles);
              });

  @Test
  public void shouldRejectSuspendIncludingProcessInstancesWithoutInstancePermission() {
    // given
    final var process = deployProcess();
    final var user = createUser();
    grantDefinitionPermission(user, PermissionType.SUSPEND_PROCESS_DEFINITION, process);
    grantBatchPermission(user, PermissionType.CREATE);

    // when
    final var rejection =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(process.getProcessDefinitionKey())
            .withIncludeProcessInstances(true)
            .expectRejection()
            .suspend(user.getUsername());

    // then
    Assertions.assertThat(rejection)
        .hasRejectionType(RejectionType.FORBIDDEN)
        .hasRejectionReason(
            "Insufficient permissions to perform operation 'SUSPEND_PROCESS_INSTANCE' on resource 'PROCESS_DEFINITION', required resource identifiers are one of '[*, %s]'"
                .formatted(process.getBpmnProcessId()));
    assertNothingChanged(rejection);
  }

  @Test
  public void shouldRejectResumeIncludingProcessInstancesWithoutInstancePermission() {
    // given
    final var process = deployProcess();
    final var user = createUser();
    grantDefinitionPermission(user, PermissionType.SUSPEND_PROCESS_DEFINITION, process);
    grantBatchPermission(user, PermissionType.CREATE);

    // when
    final var rejection =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(process.getProcessDefinitionKey())
            .withIncludeProcessInstances(true)
            .expectRejection()
            .resume(user.getUsername());

    // then
    Assertions.assertThat(rejection)
        .hasRejectionType(RejectionType.FORBIDDEN)
        .hasRejectionReason(
            "Insufficient permissions to perform operation 'SUSPEND_PROCESS_INSTANCE' on resource 'PROCESS_DEFINITION', required resource identifiers are one of '[*, %s]'"
                .formatted(process.getBpmnProcessId()));
    assertNothingChanged(rejection);
  }

  @Test
  public void shouldRejectSuspendIncludingProcessInstancesWithoutBatchPermission() {
    // given
    final var process = deployProcess();
    final var user = createUser();
    grantDefinitionPermission(user, PermissionType.SUSPEND_PROCESS_DEFINITION, process);
    grantDefinitionPermission(user, PermissionType.SUSPEND_PROCESS_INSTANCE, process);

    // when
    final var rejection =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(process.getBpmnProcessId())
            .withIncludeProcessInstances(true)
            .expectRejection()
            .suspend(user.getUsername());

    // then
    Assertions.assertThat(rejection)
        .hasRejectionType(RejectionType.FORBIDDEN)
        .hasRejectionReason(
            "Insufficient permissions to perform operation 'CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE' on resource 'BATCH'");
    assertNothingChanged(rejection);
  }

  @Test
  public void shouldRejectResumeIncludingProcessInstancesWithoutBatchPermission() {
    // given
    final var process = deployProcess();
    final var user = createUser();
    grantDefinitionPermission(user, PermissionType.SUSPEND_PROCESS_DEFINITION, process);
    grantDefinitionPermission(user, PermissionType.SUSPEND_PROCESS_INSTANCE, process);

    // when
    final var rejection =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(process.getBpmnProcessId())
            .withIncludeProcessInstances(true)
            .expectRejection()
            .resume(user.getUsername());

    // then
    Assertions.assertThat(rejection)
        .hasRejectionType(RejectionType.FORBIDDEN)
        .hasRejectionReason(
            "Insufficient permissions to perform operation 'CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE' on resource 'BATCH'");
    assertNothingChanged(rejection);
  }

  @Test
  public void shouldAcceptSuspendWithSuspendBatchPermissionOnly() {
    // given
    final var process = deployProcess();
    final var user = createUser();
    grantDefinitionPermission(user, PermissionType.SUSPEND_PROCESS_DEFINITION, process);
    grantDefinitionPermission(user, PermissionType.SUSPEND_PROCESS_INSTANCE, process);
    grantBatchPermission(user, PermissionType.CREATE_BATCH_OPERATION_SUSPEND_PROCESS_INSTANCE);

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(process.getProcessDefinitionKey())
            .withIncludeProcessInstances(true)
            .suspend(user.getUsername());

    // then
    assertThat(suspended.getIntent()).isEqualTo(ProcessDefinitionSuspensionIntent.SUSPENDED);
    assertThat(
            RecordingExporter.batchOperationCreationRecords(BatchOperationIntent.CREATED)
                .withBatchOperationKey(suspended.getValue().getBatchOperationKey())
                .exists())
        .isTrue();
  }

  /** On a single partition, the rejection is the only record the command leads to. */
  private static void assertNothingChanged(
      final Record<ProcessDefinitionSuspensionRecordValue> rejection) {
    assertThat(
            RecordingExporter.records()
                .limit(r -> r.getPosition() >= rejection.getPosition())
                .filter(r -> r.getSourceRecordPosition() == rejection.getSourceRecordPosition()))
        .extracting(Record::getValueType)
        .containsOnly(ValueType.PROCESS_DEFINITION_SUSPENSION);
    assertThat(rejection.getValue().getBatchOperationKey()).isEqualTo(-1);
  }

  private ProcessMetadataValue deployProcess() {
    return engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(Strings.newRandomValidBpmnId())
                .startEvent()
                .endEvent()
                .done())
        .deploy(DEFAULT_USER.getUsername())
        .getValue()
        .getProcessesMetadata()
        .getFirst();
  }

  private UserRecordValue createUser() {
    return engine
        .user()
        .newUser(UUID.randomUUID().toString())
        .withPassword(UUID.randomUUID().toString())
        .withName(UUID.randomUUID().toString())
        .withEmail(UUID.randomUUID().toString())
        .create()
        .getValue();
  }

  private void grantDefinitionPermission(
      final UserRecordValue user,
      final PermissionType permission,
      final ProcessMetadataValue process) {
    engine
        .authorization()
        .newAuthorization()
        .withPermissions(permission)
        .withOwnerId(user.getUsername())
        .withOwnerType(AuthorizationOwnerType.USER)
        .withResourceType(AuthorizationResourceType.PROCESS_DEFINITION)
        .withResourceMatcher(AuthorizationResourceMatcher.ID)
        .withResourceId(process.getBpmnProcessId())
        .create(DEFAULT_USER.getUsername());
  }

  private void grantBatchPermission(final UserRecordValue user, final PermissionType permission) {
    engine
        .authorization()
        .newAuthorization()
        .withPermissions(permission)
        .withOwnerId(user.getUsername())
        .withOwnerType(AuthorizationOwnerType.USER)
        .withResourceType(AuthorizationResourceType.BATCH)
        .withResourceMatcher(AuthorizationResourceMatcher.ANY)
        .withResourceId("*")
        .create(DEFAULT_USER.getUsername());
  }
}
