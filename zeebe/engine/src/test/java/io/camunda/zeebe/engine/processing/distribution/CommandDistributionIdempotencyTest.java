/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.distribution;

import static io.camunda.zeebe.engine.processing.processinstance.migration.MigrationTestUtil.extractProcessDefinitionKeyByProcessId;
import static io.camunda.zeebe.protocol.record.value.AuthorizationScope.WILDCARD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.search.filter.ProcessInstanceFilter;
import io.camunda.search.filter.ProcessInstanceFilter.Builder;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.processing.batchoperation.BatchOperationCreationCreateProcessor;
import io.camunda.zeebe.engine.processing.batchoperation.BatchOperationLifecycleManagementCancelProcessor;
import io.camunda.zeebe.engine.processing.batchoperation.BatchOperationLifecycleManagementResumeProcessor;
import io.camunda.zeebe.engine.processing.batchoperation.BatchOperationLifecycleManagementSuspendProcessor;
import io.camunda.zeebe.engine.processing.batchoperation.BatchOperationPartitionLifecycleCompletePartitionProcessor;
import io.camunda.zeebe.engine.processing.batchoperation.BatchOperationPartitionLifecycleFailPartitionProcessor;
import io.camunda.zeebe.engine.processing.clock.ClockOffsetProcessor;
import io.camunda.zeebe.engine.processing.clock.ClockPinProcessor;
import io.camunda.zeebe.engine.processing.clock.ClockResetProcessor;
import io.camunda.zeebe.engine.processing.clustervariable.ClusterVariableCreateProcessor;
import io.camunda.zeebe.engine.processing.clustervariable.ClusterVariableDeleteProcessor;
import io.camunda.zeebe.engine.processing.clustervariable.ClusterVariableUpdateProcessor;
import io.camunda.zeebe.engine.processing.deployment.DeploymentCreateProcessor;
import io.camunda.zeebe.engine.processing.globallistener.GlobalListenerBatchConfigureProcessor;
import io.camunda.zeebe.engine.processing.globallistener.GlobalListenerCreateProcessor;
import io.camunda.zeebe.engine.processing.globallistener.GlobalListenerDeleteProcessor;
import io.camunda.zeebe.engine.processing.globallistener.GlobalListenerUpdateProcessor;
import io.camunda.zeebe.engine.processing.identity.AuthorizationCreateProcessor;
import io.camunda.zeebe.engine.processing.identity.AuthorizationDeleteProcessor;
import io.camunda.zeebe.engine.processing.identity.AuthorizationUpdateProcessor;
import io.camunda.zeebe.engine.processing.identity.GroupAddEntityProcessor;
import io.camunda.zeebe.engine.processing.identity.GroupCreateProcessor;
import io.camunda.zeebe.engine.processing.identity.GroupDeleteProcessor;
import io.camunda.zeebe.engine.processing.identity.GroupRemoveEntityProcessor;
import io.camunda.zeebe.engine.processing.identity.GroupUpdateProcessor;
import io.camunda.zeebe.engine.processing.identity.MappingRuleCreateProcessor;
import io.camunda.zeebe.engine.processing.identity.MappingRuleDeleteProcessor;
import io.camunda.zeebe.engine.processing.identity.MappingRuleUpdateProcessor;
import io.camunda.zeebe.engine.processing.identity.RoleAddEntityProcessor;
import io.camunda.zeebe.engine.processing.identity.RoleCreateProcessor;
import io.camunda.zeebe.engine.processing.identity.RoleDeleteProcessor;
import io.camunda.zeebe.engine.processing.identity.RoleRemoveEntityProcessor;
import io.camunda.zeebe.engine.processing.identity.RoleUpdateProcessor;
import io.camunda.zeebe.engine.processing.message.MessageSubscriptionMigrateProcessor;
import io.camunda.zeebe.engine.processing.policy.PolicyUpdateCommitVersionProcessor;
import io.camunda.zeebe.engine.processing.processdefinition.ProcessDefinitionSuspensionResumeProcessor;
import io.camunda.zeebe.engine.processing.processdefinition.ProcessDefinitionSuspensionSuspendProcessor;
import io.camunda.zeebe.engine.processing.resource.ProcessDeleteCompleteProcessor;
import io.camunda.zeebe.engine.processing.resource.ResourceDeletionDeleteProcessor;
import io.camunda.zeebe.engine.processing.scaling.ScaleMarkPartitionBootstrappedProcessor;
import io.camunda.zeebe.engine.processing.scaling.ScaleScaleUpProcessor;
import io.camunda.zeebe.engine.processing.signal.SignalBroadcastProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.DistributedTypedRecordProcessor;
import io.camunda.zeebe.engine.processing.tenant.TenantAddEntityProcessor;
import io.camunda.zeebe.engine.processing.tenant.TenantCreateProcessor;
import io.camunda.zeebe.engine.processing.tenant.TenantDeleteProcessor;
import io.camunda.zeebe.engine.processing.tenant.TenantRemoveEntityProcessor;
import io.camunda.zeebe.engine.processing.tenant.TenantUpdateProcessor;
import io.camunda.zeebe.engine.processing.user.UserCreateProcessor;
import io.camunda.zeebe.engine.processing.user.UserDeleteProcessor;
import io.camunda.zeebe.engine.processing.user.UserUpdateProcessor;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.engine.util.TestInterPartitionCommandSender.CommandInterceptor;
import io.camunda.zeebe.engine.util.client.BatchOperationClient;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.globallistener.GlobalListenerRecord;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.AuthorizationIntent;
import io.camunda.zeebe.protocol.record.intent.BatchOperationIntent;
import io.camunda.zeebe.protocol.record.intent.ClockIntent;
import io.camunda.zeebe.protocol.record.intent.ClusterVariableIntent;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.GlobalListenerBatchIntent;
import io.camunda.zeebe.protocol.record.intent.GlobalListenerIntent;
import io.camunda.zeebe.protocol.record.intent.GroupIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.MappingRuleIntent;
import io.camunda.zeebe.protocol.record.intent.MessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceDeletionIntent;
import io.camunda.zeebe.protocol.record.intent.RoleIntent;
import io.camunda.zeebe.protocol.record.intent.SignalIntent;
import io.camunda.zeebe.protocol.record.intent.TenantIntent;
import io.camunda.zeebe.protocol.record.intent.UserIntent;
import io.camunda.zeebe.protocol.record.intent.scaling.ScaleIntent;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceMatcher;
import io.camunda.zeebe.protocol.record.value.AuthorizationResourceType;
import io.camunda.zeebe.protocol.record.value.BatchOperationCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.BatchOperationLifecycleManagementRecordValue;
import io.camunda.zeebe.protocol.record.value.BatchOperationType;
import io.camunda.zeebe.protocol.record.value.CommandDistributionRecordValue;
import io.camunda.zeebe.protocol.record.value.DeploymentRecordValue;
import io.camunda.zeebe.protocol.record.value.EntityType;
import io.camunda.zeebe.protocol.record.value.GroupRecordValue;
import io.camunda.zeebe.protocol.record.value.MappingRuleRecordValue;
import io.camunda.zeebe.protocol.record.value.PermissionType;
import io.camunda.zeebe.protocol.record.value.PolicyUpdateRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceMigrationRecordValue;
import io.camunda.zeebe.protocol.record.value.RoleRecordValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.protocol.record.value.TenantRecordValue;
import io.camunda.zeebe.protocol.record.value.UserRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.platform.commons.support.ReflectionSupport;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import org.junit.runners.Parameterized.Parameters;

@RunWith(Parameterized.class)
public class CommandDistributionIdempotencyTest {

  @ClassRule
  public static final EngineRule ENGINE =
      EngineRule.multiplePartition(2)
          .withEngineConfig(c -> c.setBatchOperationSchedulerInterval(Duration.ofDays(1)))
          .withSearchClientsProxy(SearchClientsProxy.noop());

  private static final Set<Class<?>> DISTRIBUTING_PROCESSORS =
      new HashSet<>(
          ReflectionSupport.findAllClassesInPackage(
              "io.camunda.zeebe.engine.processing",
              // also the processors that extend an abstract distributed processor, like the
              // identity processors; anonymous classes are test doubles, not engine processors
              c ->
                  DistributedTypedRecordProcessor.class.isAssignableFrom(c)
                      && !c.isInterface()
                      && !c.isAnonymousClass()
                      && !Modifier.isAbstract(c.getModifiers()),
              ignored -> true));

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final Scenario scenario;
  private final Class<?> processor;
  private AcknowledgementInterceptor interceptor;

  public CommandDistributionIdempotencyTest(
      final String testName, final Scenario scenario, final Class<?> processor) {
    this.scenario = scenario;
    this.processor = processor;
  }

  @After
  public void updateTestedProcessors() {
    DISTRIBUTING_PROCESSORS.remove(processor);
  }

  @AfterClass
  public static void assertAllProcessorsTested() {
    if (!DISTRIBUTING_PROCESSORS.isEmpty()) {
      fail("No test scenario found for processors: '%s'".formatted(DISTRIBUTING_PROCESSORS));
    }
  }

  @Parameters(name = "{0}")
  public static Collection<Object[]> scenarios() {
    return Arrays.asList(
        new Object[][] {
          {
            "Authorization.CREATE is idempotent",
            new Scenario(
                ValueType.AUTHORIZATION,
                AuthorizationIntent.CREATE,
                () -> {
                  final var user = createUser();
                  return ENGINE
                      .authorization()
                      .newAuthorization()
                      .withOwnerId(user.getValue().getUsername())
                      .withResourceMatcher(WILDCARD.getMatcher())
                      .withResourceId(WILDCARD.getResourceId())
                      .withResourceType(AuthorizationResourceType.USER)
                      .withPermissions(PermissionType.READ)
                      .create();
                }),
            AuthorizationCreateProcessor.class
          },
          {
            "Authorization.DELETE is idempotent",
            new Scenario(
                ValueType.AUTHORIZATION,
                AuthorizationIntent.DELETE,
                () -> {
                  final var user = createUser();
                  final var key =
                      ENGINE
                          .authorization()
                          .newAuthorization()
                          .withOwnerId(user.getValue().getUsername())
                          .withResourceMatcher(WILDCARD.getMatcher())
                          .withResourceId(WILDCARD.getResourceId())
                          .withResourceType(AuthorizationResourceType.USER)
                          .withPermissions(PermissionType.READ)
                          .create()
                          .getValue()
                          .getAuthorizationKey();

                  return ENGINE.authorization().deleteAuthorization(key).delete();
                }),
            AuthorizationDeleteProcessor.class
          },
          {
            "Authorization.UPDATE is idempotent",
            new Scenario(
                ValueType.AUTHORIZATION,
                AuthorizationIntent.UPDATE,
                () -> {
                  final var user = createUser();
                  final var key =
                      ENGINE
                          .authorization()
                          .newAuthorization()
                          .withOwnerId(user.getValue().getUsername())
                          .withResourceMatcher(WILDCARD.getMatcher())
                          .withResourceId(WILDCARD.getResourceId())
                          .withResourceType(AuthorizationResourceType.USER)
                          .withPermissions(PermissionType.READ)
                          .create()
                          .getValue()
                          .getAuthorizationKey();

                  return ENGINE
                      .authorization()
                      .updateAuthorization(key)
                      .withResourceMatcher(AuthorizationResourceMatcher.ID)
                      .withResourceId("user-id")
                      .update();
                }),
            AuthorizationUpdateProcessor.class
          },
          {
            "BatchOperation.CREATE is idempotent",
            new Scenario(
                ValueType.BATCH_OPERATION_CREATION,
                BatchOperationIntent.CREATE,
                () ->
                    ENGINE
                        .batchOperation()
                        .newCreation(BatchOperationType.CANCEL_PROCESS_INSTANCE)
                        .withFilter(
                            new UnsafeBuffer(
                                MsgPackConverter.convertToMsgPack(
                                    new ProcessInstanceFilter.Builder()
                                        .processInstanceKeys(1L, 3L, 8L)
                                        .build())))
                        .create()),
            BatchOperationCreationCreateProcessor.class
          },
          {
            "BatchOperation.CANCEL is idempotent",
            new Scenario(
                ValueType.BATCH_OPERATION_LIFECYCLE_MANAGEMENT,
                BatchOperationIntent.CANCEL,
                () -> {
                  final var batchOperation = createBatchOperation();
                  return ENGINE
                      .batchOperation()
                      .newLifecycle()
                      .withBatchOperationKey(batchOperation.getKey())
                      .cancel();
                }),
            BatchOperationLifecycleManagementCancelProcessor.class
          },
          {
            "BatchOperation.SUSPEND is idempotent",
            new Scenario(
                ValueType.BATCH_OPERATION_LIFECYCLE_MANAGEMENT,
                BatchOperationIntent.SUSPEND,
                () -> {
                  final var batchOperation = createBatchOperation();
                  return ENGINE
                      .batchOperation()
                      .newLifecycle()
                      .withBatchOperationKey(batchOperation.getKey())
                      .suspend();
                }),
            BatchOperationLifecycleManagementSuspendProcessor.class
          },
          {
            "BatchOperation.RESUME is idempotent",
            new Scenario(
                ValueType.BATCH_OPERATION_LIFECYCLE_MANAGEMENT,
                BatchOperationIntent.RESUME,
                () -> {
                  final var batchOperation = createBatchOperation();
                  suspendBatchOperation(batchOperation.getKey());
                  return ENGINE
                      .batchOperation()
                      .newLifecycle()
                      .withBatchOperationKey(batchOperation.getKey())
                      .resume();
                }),
            BatchOperationLifecycleManagementResumeProcessor.class
          },
          {
            "BatchOperation.FAIL_PARTITION is idempotent",
            new Scenario(
                ValueType.BATCH_OPERATION_PARTITION_LIFECYCLE,
                BatchOperationIntent.FAIL_PARTITION,
                () -> {
                  // create BO on partition 2 to enforce distribution later
                  final var batchOperation = createBatchOperation(2);
                  return ENGINE
                      .batchOperation()
                      .newPartitionLifecycle()
                      .withBatchOperationKey(batchOperation.getKey())
                      .fail();
                }),
            BatchOperationPartitionLifecycleFailPartitionProcessor.class
          },
          {
            "BatchOperation.COMPLETE_PARTITION is idempotent",
            new Scenario(
                ValueType.BATCH_OPERATION_PARTITION_LIFECYCLE,
                BatchOperationIntent.COMPLETE_PARTITION,
                () -> {
                  // create BO on partition 2 to enforce distribution later
                  final var batchOperation = createBatchOperation(2);
                  return ENGINE
                      .batchOperation()
                      .newExecution()
                      .withBatchOperationKey(batchOperation.getKey())
                      .execute();
                }),
            BatchOperationPartitionLifecycleCompletePartitionProcessor.class
          },
          {
            "Clock.PIN is idempotent",
            new Scenario(
                ValueType.CLOCK,
                ClockIntent.PIN,
                () -> {
                  final var record = ENGINE.clock().pinAt(Instant.now());
                  ENGINE.clock().reset(); // reset immediately to avoid timing issues
                  return record;
                }),
            ClockPinProcessor.class
          },
          {
            "Clock.OFFSET is idempotent",
            new Scenario(
                ValueType.CLOCK,
                ClockIntent.OFFSET,
                () -> {
                  // a small offset, so the reset below does not delay scheduled tasks like the
                  // retry of this distribution
                  final var record = ENGINE.clock().offsetBy(Duration.ofMillis(1));
                  ENGINE.clock().reset(); // reset immediately to avoid timing issues
                  return record;
                }),
            ClockOffsetProcessor.class
          },
          {
            "Clock.RESET is idempotent",
            new Scenario(ValueType.CLOCK, ClockIntent.RESET, () -> ENGINE.clock().reset()),
            ClockResetProcessor.class
          },
          {
            "CommandDistribution.COMPLETE_PARTITION is idempotent",
            new Scenario(
                ValueType.COMMAND_DISTRIBUTION,
                CommandDistributionIntent.COMPLETE_PARTITION,
                CommandDistributionIdempotencyTest::writeComplete,
                true,
                2,
                1),
            CommandDistributionCompletePartitionProcessor.class
          },
          {
            "Deployment.CREATE is idempotent",
            new Scenario(
                ValueType.DEPLOYMENT,
                DeploymentIntent.CREATE,
                CommandDistributionIdempotencyTest::deployProcess),
            DeploymentCreateProcessor.class
          },
          {
            "Deployment.CREATE is idempotent (with agent definition)",
            new Scenario(
                ValueType.DEPLOYMENT,
                DeploymentIntent.CREATE,
                CommandDistributionIdempotencyTest::deployProcessWithAgentDefinition),
            DeploymentCreateProcessor.class
          },
          {
            "Group.CREATE is idempotent",
            new Scenario(
                ValueType.GROUP,
                GroupIntent.CREATE,
                () -> createGroup(Strings.newRandomValidIdentityId())),
            GroupCreateProcessor.class
          },
          {
            "Group.DELETE is idempotent",
            new Scenario(
                ValueType.GROUP,
                GroupIntent.DELETE,
                () -> {
                  final var groupId = UUID.randomUUID().toString();
                  createGroup(groupId);
                  return ENGINE.group().deleteGroup(groupId).delete();
                }),
            GroupDeleteProcessor.class
          },
          {
            "Group.UPDATE is idempotent",
            new Scenario(
                ValueType.GROUP,
                GroupIntent.UPDATE,
                () -> {
                  final var groupId = UUID.randomUUID().toString();
                  createGroup(groupId);
                  return ENGINE
                      .group()
                      .updateGroup(groupId)
                      .withName(UUID.randomUUID().toString())
                      .update();
                }),
            GroupUpdateProcessor.class
          },
          {
            "Group.ADD_ENTITY is idempotent",
            new Scenario(
                ValueType.GROUP,
                GroupIntent.ADD_ENTITY,
                () -> {
                  final var groupId = Strings.newRandomValidIdentityId();
                  createGroup(groupId);
                  final var username = createUser().getValue().getUsername();
                  return ENGINE
                      .group()
                      .addEntity(groupId)
                      .withEntityId(username)
                      .withEntityType(EntityType.USER)
                      .add();
                }),
            GroupAddEntityProcessor.class
          },
          {
            "Group.REMOVE_ENTITY is idempotent",
            new Scenario(
                ValueType.GROUP,
                GroupIntent.REMOVE_ENTITY,
                () -> {
                  final var groupId = Strings.newRandomValidIdentityId();
                  createGroup(groupId);
                  final var username = createUser().getValue().getUsername();
                  ENGINE
                      .group()
                      .addEntity(groupId)
                      .withEntityId(username)
                      .withEntityType(EntityType.USER)
                      .add();
                  return ENGINE
                      .group()
                      .removeEntity(groupId)
                      .withEntityId(username)
                      .withEntityType(EntityType.USER)
                      .remove();
                }),
            GroupRemoveEntityProcessor.class
          },
          {
            "Mapping.CREATE is idempotent",
            new Scenario(
                ValueType.MAPPING_RULE,
                MappingRuleIntent.CREATE,
                CommandDistributionIdempotencyTest::createMappingRule),
            MappingRuleCreateProcessor.class
          },
          {
            "Mapping.UPDATE is idempotent",
            new Scenario(
                ValueType.MAPPING_RULE,
                MappingRuleIntent.UPDATE,
                () -> {
                  final var mappingRule = createMappingRule();
                  return ENGINE
                      .mappingRule()
                      .updateMappingRule(mappingRule.getValue().getMappingRuleId())
                      .withName(mappingRule.getValue().getName())
                      .withClaimName(mappingRule.getValue().getClaimName())
                      .withClaimValue(mappingRule.getValue().getClaimValue())
                      .update();
                }),
            MappingRuleUpdateProcessor.class
          },
          {
            "Mapping.DELETE is idempotent",
            new Scenario(
                ValueType.MAPPING_RULE,
                MappingRuleIntent.DELETE,
                () -> {
                  final var mappingRule = createMappingRule();
                  return ENGINE
                      .mappingRule()
                      .deleteMappingRule(mappingRule.getValue().getMappingRuleId())
                      .delete();
                }),
            MappingRuleDeleteProcessor.class
          },
          {
            "PolicyUpdate.COMMIT_VERSION is idempotent",
            new Scenario(
                ValueType.POLICY_UPDATE,
                PolicyUpdateIntent.COMMIT_VERSION,
                CommandDistributionIdempotencyTest::commitPolicyVersion),
            PolicyUpdateCommitVersionProcessor.class
          },
          {
            "ProcessDefinitionSuspension.SUSPEND is idempotent",
            new Scenario(
                ValueType.PROCESS_DEFINITION_SUSPENSION,
                ProcessDefinitionSuspensionIntent.SUSPEND,
                () ->
                    ENGINE
                        .processDefinitionSuspension()
                        .withProcessDefinitionKey(deployProcessWithUniqueId())
                        .suspend()),
            ProcessDefinitionSuspensionSuspendProcessor.class
          },
          {
            "ProcessDefinitionSuspension.RESUME is idempotent",
            new Scenario(
                ValueType.PROCESS_DEFINITION_SUSPENSION,
                ProcessDefinitionSuspensionIntent.RESUME,
                () -> {
                  final long processDefinitionKey = deployProcessWithUniqueId();
                  ENGINE
                      .processDefinitionSuspension()
                      .withProcessDefinitionKey(processDefinitionKey)
                      .suspend();
                  return ENGINE
                      .processDefinitionSuspension()
                      .withProcessDefinitionKey(processDefinitionKey)
                      .resume();
                }),
            ProcessDefinitionSuspensionResumeProcessor.class
          },
          {
            "ResourceDeletion.DELETE is idempotent",
            new Scenario(
                ValueType.RESOURCE_DELETION,
                ResourceDeletionIntent.DELETE,
                () -> {
                  final var process = deployProcess();
                  return ENGINE
                      .resourceDeletion()
                      .withResourceKey(
                          process
                              .getValue()
                              .getProcessesMetadata()
                              .getFirst()
                              .getProcessDefinitionKey())
                      .delete();
                }),
            ResourceDeletionDeleteProcessor.class
          },
          {
            "ResourceDeletion.DELETE is idempotent (with agent definition)",
            new Scenario(
                ValueType.RESOURCE_DELETION,
                ResourceDeletionIntent.DELETE,
                () -> {
                  final var process = deployProcessWithAgentDefinition();
                  return ENGINE
                      .resourceDeletion()
                      .withResourceKey(
                          process
                              .getValue()
                              .getProcessesMetadata()
                              .getFirst()
                              .getProcessDefinitionKey())
                      .delete();
                }),
            ResourceDeletionDeleteProcessor.class
          },
          {
            "Process.DELETE_COMPLETE is idempotent",
            new Scenario(
                ValueType.PROCESS,
                ProcessIntent.DELETE_COMPLETE,
                () -> {
                  // A follower partition (2) reports it has finished draining a definition by
                  // distributing DELETE_COMPLETE to the deployment partition (1). Write the
                  // COMPLETE_PARTITION
                  // command directly onto partition 2 so ProcessDeleteCompleteProcessor distributes
                  // it. The drain set is empty (seeding is out of this change's scope), so the
                  // receiver only acknowledges - a no-op COMPLETE_PARTITION is still distributed
                  // idempotently.
                  final long reportKey = Protocol.encodePartitionId(2, 1L);
                  final var process =
                      new ProcessRecord()
                          .setBpmnProcessId("process")
                          .setVersion(1)
                          .setKey(Protocol.encodePartitionId(1, 100L))
                          .setResourceName("process.bpmn")
                          .setTenantId(TenantOwned.DEFAULT_TENANT_IDENTIFIER)
                          .setDeploymentKey(Protocol.encodePartitionId(1, 99L));
                  ENGINE.writeCommandOnPartition(
                      2, reportKey, ProcessIntent.DELETE_COMPLETE, process);
                  return RecordingExporter.commandDistributionRecords(
                          CommandDistributionIntent.STARTED)
                      .withPartitionId(2)
                      .withRecordKey(reportKey)
                      .getFirst();
                },
                true,
                2,
                1),
            ProcessDeleteCompleteProcessor.class
          },
          {
            "Role.CREATE is idempotent",
            new Scenario(
                ValueType.ROLE, RoleIntent.CREATE, CommandDistributionIdempotencyTest::createRole),
            RoleCreateProcessor.class
          },
          {
            "Role.DELETE is idempotent",
            new Scenario(
                ValueType.ROLE,
                RoleIntent.DELETE,
                () -> {
                  final Record<RoleRecordValue> role = createRole();
                  return ENGINE.role().deleteRole(role.getValue().getRoleId()).delete();
                }),
            RoleDeleteProcessor.class
          },
          {
            "Role.UPDATE is idempotent",
            new Scenario(
                ValueType.ROLE,
                RoleIntent.UPDATE,
                () -> {
                  final var role = createRole();
                  return ENGINE
                      .role()
                      .updateRole(role.getValue().getRoleId())
                      .withName(UUID.randomUUID().toString())
                      .update();
                }),
            RoleUpdateProcessor.class
          },
          {
            "Role.ADD_ENTITY is idempotent",
            new Scenario(
                ValueType.ROLE,
                RoleIntent.ADD_ENTITY,
                () -> {
                  final var role = createRole();
                  final var user = createUser();
                  return ENGINE
                      .role()
                      .addEntity(role.getValue().getRoleId())
                      .withEntityId(user.getValue().getUsername())
                      .withEntityType(EntityType.USER)
                      .add();
                }),
            RoleAddEntityProcessor.class
          },
          {
            "Role.REMOVE_ENTITY is idempotent",
            new Scenario(
                ValueType.ROLE,
                RoleIntent.REMOVE_ENTITY,
                () -> {
                  final var role = createRole().getValue();
                  final var user = createUser().getValue();
                  ENGINE
                      .role()
                      .addEntity(role.getRoleId())
                      .withEntityId(user.getUsername())
                      .withEntityType(EntityType.USER)
                      .add();
                  return ENGINE
                      .role()
                      .removeEntity(role.getRoleId())
                      .withEntityId(user.getUsername())
                      .withEntityType(EntityType.USER)
                      .remove();
                }),
            RoleRemoveEntityProcessor.class
          },
          {
            "Signal.BROADCAST is idempotent",
            new Scenario(
                ValueType.SIGNAL,
                SignalIntent.BROADCAST,
                () -> ENGINE.signal().withSignalName(UUID.randomUUID().toString()).broadcast()),
            SignalBroadcastProcessor.class
          },
          {
            "Tenant.CREATE is idempotent",
            new Scenario(
                ValueType.TENANT,
                TenantIntent.CREATE,
                CommandDistributionIdempotencyTest::createTenant),
            TenantCreateProcessor.class
          },
          {
            "Tenant.DELETE is idempotent",
            new Scenario(
                ValueType.TENANT,
                TenantIntent.DELETE,
                () -> {
                  final var tenant = createTenant();
                  return ENGINE.tenant().deleteTenant(tenant.getValue().getTenantId()).delete();
                }),
            TenantDeleteProcessor.class
          },
          {
            "Tenant.UPDATE is idempotent",
            new Scenario(
                ValueType.TENANT,
                TenantIntent.UPDATE,
                () -> {
                  final var tenant = createTenant();
                  return ENGINE
                      .tenant()
                      .updateTenant(tenant.getValue().getTenantId())
                      .withName(UUID.randomUUID().toString())
                      .update();
                }),
            TenantUpdateProcessor.class
          },
          {
            "Tenant.ADD_ENTITY is idempotent",
            new Scenario(
                ValueType.TENANT,
                TenantIntent.ADD_ENTITY,
                () -> {
                  final var tenant = createTenant();
                  final var user = createUser();
                  return ENGINE
                      .tenant()
                      .addEntity(tenant.getValue().getTenantId())
                      .withEntityId(user.getValue().getUsername())
                      .withEntityType(EntityType.USER)
                      .add();
                }),
            TenantAddEntityProcessor.class
          },
          {
            "Tenant.REMOVE_ENTITY is idempotent",
            new Scenario(
                ValueType.TENANT,
                TenantIntent.REMOVE_ENTITY,
                () -> {
                  final var tenant = createTenant();
                  final var user = createUser();
                  ENGINE
                      .tenant()
                      .addEntity(tenant.getValue().getTenantId())
                      .withEntityId(user.getValue().getUsername())
                      .withEntityType(EntityType.USER)
                      .add();
                  return ENGINE
                      .tenant()
                      .removeEntity(tenant.getValue().getTenantId())
                      .withEntityId(user.getValue().getUsername())
                      .withEntityType(EntityType.USER)
                      .remove();
                }),
            TenantRemoveEntityProcessor.class
          },
          {
            "User.CREATE is idempotent",
            new Scenario(
                ValueType.USER, UserIntent.CREATE, CommandDistributionIdempotencyTest::createUser),
            UserCreateProcessor.class
          },
          {
            "User.DELETE is idempotent",
            new Scenario(
                ValueType.USER,
                UserIntent.DELETE,
                () -> {
                  final var user = createUser();
                  return ENGINE.user().deleteUser(user.getValue().getUsername()).delete();
                }),
            UserDeleteProcessor.class,
          },
          {
            "User.UPDATE is idempotent",
            new Scenario(
                ValueType.USER,
                UserIntent.UPDATE,
                () -> {
                  final var user = createUser();
                  return ENGINE
                      .user()
                      .updateUser()
                      .withUsername(user.getValue().getUsername())
                      .withName(UUID.randomUUID().toString())
                      .update();
                }),
            UserUpdateProcessor.class
          },
          {
            "ClusterVariable.CREATE is idempotent",
            new Scenario(
                ValueType.CLUSTER_VARIABLE,
                ClusterVariableIntent.CREATE,
                () ->
                    ENGINE
                        .clusterVariables()
                        .withName("KEY_1")
                        .setGlobalScope()
                        .withValue("\"VALUE\"")
                        .create()),
            ClusterVariableCreateProcessor.class
          },
          {
            "ClusterVariable.UPDATE is idempotent",
            new Scenario(
                ValueType.CLUSTER_VARIABLE,
                ClusterVariableIntent.UPDATE,
                () ->
                    ENGINE
                        .clusterVariables()
                        .withName("KEY_1")
                        .setGlobalScope()
                        .withValue("\"VALUE\"")
                        .update()),
            ClusterVariableUpdateProcessor.class
          },
          {
            "ClusterVariable.DELETE is idempotent",
            new Scenario(
                ValueType.CLUSTER_VARIABLE,
                ClusterVariableIntent.DELETE,
                () -> {
                  ENGINE
                      .clusterVariables()
                      .withName("KEY_2")
                      .setGlobalScope()
                      .withValue("\"VALUE\"")
                      .create();
                  return ENGINE.clusterVariables().setGlobalScope().withName("KEY_2").delete();
                }),
            ClusterVariableDeleteProcessor.class
          },
          {
            "MessageSubscription.MIGRATE is idempotent",
            new Scenario(
                ValueType.MESSAGE_SUBSCRIPTION,
                MessageSubscriptionIntent.MIGRATE,
                CommandDistributionIdempotencyTest::migrateMessageSubscription),
            MessageSubscriptionMigrateProcessor.class
          },
          {
            "GlobalListenerBatch.CONFIGURE is idempotent",
            new Scenario(
                ValueType.GLOBAL_LISTENER_BATCH,
                GlobalListenerBatchIntent.CONFIGURE,
                () ->
                    ENGINE
                        .globalListenerBatch()
                        .withListener(
                            new GlobalListenerRecord()
                                .setId("GlobalListener_global1")
                                .setType("global1")
                                .addEventType("all"))
                        .configure()),
            GlobalListenerBatchConfigureProcessor.class
          },
          {
            "GlobalListener.CREATE is idempotent",
            new Scenario(
                ValueType.GLOBAL_LISTENER,
                GlobalListenerIntent.CREATE,
                () ->
                    ENGINE
                        .globalListener()
                        .withId("my-listener-to-create")
                        .withType("job1")
                        .withEventTypes("all")
                        .create()),
            GlobalListenerCreateProcessor.class
          },
          {
            "GlobalListener.UPDATE is idempotent",
            new Scenario(
                ValueType.GLOBAL_LISTENER,
                GlobalListenerIntent.UPDATE,
                () -> {
                  ENGINE
                      .globalListener()
                      .withId("my-listener-to-update")
                      .withType("job1")
                      .withEventTypes("all")
                      .create();

                  return ENGINE
                      .globalListener()
                      .withId("my-listener-to-update")
                      .withType("job2")
                      .withEventTypes("creating", "updating")
                      .update();
                }),
            GlobalListenerUpdateProcessor.class
          },
          {
            "GlobalListener.DELETE is idempotent",
            new Scenario(
                ValueType.GLOBAL_LISTENER,
                GlobalListenerIntent.DELETE,
                () -> {
                  ENGINE
                      .globalListener()
                      .withId("my-listener-to-delete")
                      .withType("job1")
                      .withEventTypes("all")
                      .create();
                  return ENGINE.globalListener().withId("my-listener-to-delete").delete();
                }),
            GlobalListenerDeleteProcessor.class
          },
          {
            "Scale.SCALE_UP is idempotent",
            new Scenario(
                ValueType.SCALE,
                ScaleIntent.SCALE_UP,
                () -> ENGINE.scale().scaleUp().scaleUp(3),
                // distribution of SCALE_UP can't complete because it's only enqueued for partition
                // 3.
                false),
            ScaleScaleUpProcessor.class,
          },
          {
            "Scale.MARK_PARTITION_BOOTSTRAPPED is idempotent",
            new Scenario(
                ValueType.SCALE,
                ScaleIntent.MARK_PARTITION_BOOTSTRAPPED,
                () -> ENGINE.scale().markPartitionBootstrapped().markBootstrapped(3),
                // EngineRule does not support a dynamic number of partitions
                false),
            ScaleMarkPartitionBootstrappedProcessor.class
          }
        });
  }

  @Before
  public void setup() {
    interceptor = AcknowledgementInterceptor.create(scenario);
  }

  @After
  public void tearDown() {
    interceptor.close();
    interceptor = null;
  }

  @Test
  public void test() {
    // when we trigger the scenario and initiate command distribution
    final var event = scenario.commandSender.sendCommand();
    final var distributionCommand =
        RecordingExporter.commandDistributionRecords(CommandDistributionIntent.STARTED)
            .withSourceRecordPosition(event.getSourceRecordPosition())
            .filter(a -> scenario.matches(a.getValue()))
            .getFirst();

    // given we intercept the first acknowledgement of the command distribution
    interceptor.enable(distributionCommand);

    // then we expect the command will written to the target partition twice (retry)
    RecordingExporter.await()
        .untilAsserted(
            () -> {
              // wait for retry mechanism to trigger second distribution
              // (while we intercepted the first acknowledgement)
              ENGINE
                  .getClock()
                  .addTime(EngineConfiguration.DEFAULT_COMMAND_REDISTRIBUTION_INTERVAL);

              // Make sure we have two records on the target partition
              assertThat(
                      RecordingExporter.records()
                          .onlyCommands()
                          .withPartitionId(scenario.targetPartition())
                          .withValueType(distributionCommand.getValue().getValueType())
                          .withIntent(distributionCommand.getValue().getIntent())
                          .withRecordKey(distributionCommand.getKey())
                          .limit(2))
                  .hasSize(2);
            });

    // then we expect the distribution still finishes based on the second (retried) acknowledgement
    if (scenario.assertDistributionFinishes) {
      assertThat(
              RecordingExporter.commandDistributionRecords(CommandDistributionIntent.FINISHED)
                  .withPartitionId(scenario.sourcePartition())
                  .withRecordKey(distributionCommand.getKey())
                  .exists())
          .isTrue();
    }
  }

  private static Record<BatchOperationCreationRecordValue> createBatchOperation() {
    return createBatchOperation(BatchOperationClient.DEFAULT_PARTITION);
  }

  private static Record<BatchOperationCreationRecordValue> createBatchOperation(
      final int partitionId) {
    final Record<BatchOperationCreationRecordValue> batchOperationCreationRecordValueRecord =
        ENGINE
            .batchOperation()
            .newCreation(BatchOperationType.CANCEL_PROCESS_INSTANCE)
            .onPartition(partitionId)
            .withFilter(
                new UnsafeBuffer(
                    MsgPackConverter.convertToMsgPack(
                        new Builder().processInstanceKeys(1L, 3L, 8L).build())))
            .create();

    if (partitionId != BatchOperationClient.DEFAULT_PARTITION) {
      // Wait until the batch is also on default partition
      RecordingExporter.batchOperationCreationRecords()
          .withPartitionId(BatchOperationClient.DEFAULT_PARTITION)
          .withIntent(BatchOperationIntent.CREATED)
          .await();
    }

    return batchOperationCreationRecordValueRecord;
  }

  private static Record<BatchOperationLifecycleManagementRecordValue> suspendBatchOperation(
      final long batchKey) {
    return ENGINE.batchOperation().newLifecycle().withBatchOperationKey(batchKey).suspend();
  }

  private static Record<UserRecordValue> createUser() {
    return ENGINE
        .user()
        .newUser(UUID.randomUUID().toString())
        .withName("name")
        .withEmail("email")
        .withPassword("password")
        .create();
  }

  private static Record<GroupRecordValue> createGroup(final String groupId) {
    return ENGINE.group().newGroup(groupId).withName(UUID.randomUUID().toString()).create();
  }

  private static Record<RoleRecordValue> createRole() {
    return ENGINE.role().newRole(UUID.randomUUID().toString()).create();
  }

  private static Record<TenantRecordValue> createTenant() {
    return ENGINE
        .tenant()
        .newTenant()
        .withName(UUID.randomUUID().toString())
        .withTenantId(UUID.randomUUID().toString())
        .create();
  }

  private static Record<MappingRuleRecordValue> createMappingRule() {
    return ENGINE
        .mappingRule()
        .newMappingRule(UUID.randomUUID().toString())
        .withClaimName(UUID.randomUUID().toString())
        .withClaimValue(UUID.randomUUID().toString())
        .withName(UUID.randomUUID().toString())
        .create();
  }

  /**
   * Appends a policy update of one chunk, as the broker does, because a policy update cannot be
   * sent through the command API. Applying the chunk writes the commit, which only commits an open
   * update.
   */
  private static Record<PolicyUpdateRecordValue> commitPolicyVersion() {
    final var update =
        new PolicyUpdateRecord()
            .setPolicyId("policy-" + UUID.randomUUID())
            .setPolicyVersion(1)
            .setUpdateId("update-" + UUID.randomUUID())
            .setChunkIndex(0)
            .setChunkCount(1);
    ENGINE.writeRecords(
        RecordToWrite.commandWithoutClaims().policyUpdate(PolicyUpdateIntent.APPEND_CHUNK, update));
    return RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.VERSION_COMMITTED)
        .withPartitionId(1)
        .filter(record -> record.getValue().getUpdateId().equals(update.getUpdateId()))
        .getFirst();
  }

  /**
   * Writes a COMPLETE_PARTITION that partition 2 completed a distribution of partition 1, as a new
   * command on partition 2, which distributes it to partition 1.
   */
  private static Record<CommandDistributionRecordValue> writeComplete() {
    final var complete =
        new CommandDistributionRecord()
            .setPartitionId(2)
            .setValueType(ValueType.DEPLOYMENT)
            .setIntent(DeploymentIntent.CREATE)
            .setDistributionKey(Protocol.encodePartitionId(1, 1L));
    ENGINE.writeCommandOnPartition(2, -1L, CommandDistributionIntent.COMPLETE_PARTITION, complete);
    return RecordingExporter.commandDistributionRecords(CommandDistributionIntent.STARTED)
        .withPartitionId(2)
        .filter(record -> record.getValue().getValueType() == ValueType.COMMAND_DISTRIBUTION)
        .getFirst();
  }

  private static Record<DeploymentRecordValue> deployProcess() {
    return ENGINE
        .deployment()
        .withXmlResource(
            "process.bpmn", Bpmn.createExecutableProcess().startEvent().endEvent().done())
        .expectCreated()
        .deploy();
  }

  /**
   * Suspend and resume are only distributed when a version changes, so each scenario needs a
   * version that no earlier scenario suspended on the shared engine.
   */
  private static long deployProcessWithUniqueId() {
    return ENGINE
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(Strings.newRandomValidBpmnId())
                .startEvent()
                .endEvent()
                .done())
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  private static Record<DeploymentRecordValue> deployProcessWithAgentDefinition() {
    return ENGINE
        .deployment()
        .withXmlResource(
            "process.bpmn",
            Bpmn.createExecutableProcess()
                .startEvent()
                .serviceTask(
                    "agent-task",
                    t -> t.zeebeJobType("agent-task-job").zeebeAiAgentTaskDefinition())
                .endEvent()
                .done())
        .expectCreated()
        .deploy();
  }

  private static Record<ProcessInstanceMigrationRecordValue> migrateMessageSubscription() {
    // given
    final String processId = "process1";
    final String targetProcessId = "process2";
    // the process instance on partition 1 will wait for a message published on 2
    final var correlationKey = "correlationKey";

    final var deployment =
        ENGINE
            .deployment()
            .withXmlResource(
                Bpmn.createExecutableProcess(processId)
                    .startEvent()
                    .userTask("A")
                    .boundaryEvent("boundary1")
                    .message(m -> m.name("message").zeebeCorrelationKeyExpression("key1"))
                    .endEvent()
                    .moveToActivity("A")
                    .endEvent()
                    .done())
            .withXmlResource(
                Bpmn.createExecutableProcess(targetProcessId)
                    .startEvent()
                    .userTask("B")
                    .boundaryEvent("boundary2")
                    .message(m -> m.name("message").zeebeCorrelationKeyExpression("key2"))
                    .endEvent()
                    .moveToActivity("B")
                    .endEvent()
                    .done())
            .deploy();
    final long targetProcessDefinitionKey =
        extractProcessDefinitionKeyByProcessId(deployment, targetProcessId);

    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariables(Map.of("key1", correlationKey))
            .create();

    RecordingExporter.messageSubscriptionRecords(MessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();

    // when
    return ENGINE
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .migration()
        .withTargetProcessDefinitionKey(targetProcessDefinitionKey)
        .addMappingInstruction("A", "B")
        .addMappingInstruction("boundary1", "boundary2")
        .migrate();
  }

  private record Scenario(
      ValueType valueType,
      Intent intent,
      CommandSender commandSender,
      boolean assertDistributionFinishes,
      int sourcePartition,
      int targetPartition) {

    public Scenario(
        final ValueType valueType, final Intent intent, final CommandSender commandSender) {
      this(valueType, intent, commandSender, true);
    }

    public Scenario(
        final ValueType valueType,
        final Intent intent,
        final CommandSender commandSender,
        final boolean assertDistributionFinishes) {
      // by default a command originates on partition 1 and is distributed to partition 2
      this(valueType, intent, commandSender, assertDistributionFinishes, 1, 2);
    }

    public boolean matches(final CommandDistributionRecordValue record) {
      return record.getValueType() == valueType && record.getIntent() == intent;
    }
  }

  private static class AcknowledgementInterceptor {
    private final CompletableFuture<Record<CommandDistributionRecordValue>> signal =
        new CompletableFuture();
    private final AtomicInteger acknowledgeCount = new AtomicInteger(0);

    private final Scenario scenario;

    public AcknowledgementInterceptor(final Scenario scenario) {
      this.scenario = scenario;
    }

    /**
     * Creates an interceptor for the given scenario and registers it with the engine
     *
     * @param scenario to match with the intercepted commands
     * @return interceptor instance create
     */
    public static AcknowledgementInterceptor create(final Scenario scenario) {
      final var interceptor = new AcknowledgementInterceptor(scenario);
      ENGINE.interceptInterPartitionCommands(interceptor::shouldPassCommand);
      return interceptor;
    }

    /**
     * Closes the interceptor
     *
     * <p>It cancels the future it might wait for to unblock the thread and unregisters it from the
     * engine
     */
    public void close() {
      ENGINE.interceptInterPartitionCommands(CommandInterceptor.SEND_ALL);

      if (signal.isCompletedExceptionally()) {
        fail(
            "Interceptor hasn't received a signal in time, and thus couldn't do any interceptions");
      } else {
        signal.cancel(true);
      }
    }

    /**
     * Signals that the initial command distribution started and allows to identify the
     * acknowledgements we want to intercept
     *
     * @param distributionCommand
     */
    public void enable(final Record<CommandDistributionRecordValue> distributionCommand) {
      signal.complete(distributionCommand);
    }

    /**
     * This method will be called for all inter-partition commands
     *
     * <p>Attention: this also means for commands that are not related to the scenario, or we don't
     * want to swallow
     */
    private boolean shouldPassCommand(
        final int targetPartitionId,
        final ValueType valueType,
        final Intent intent,
        final Long recordKey,
        final UnifiedRecordValue commandValue) {

      if (matchesScenario(intent, recordKey, commandValue)) {
        // intercept the first acknowledgement, pass on the rest
        return acknowledgeCount.incrementAndGet() > 1;
      }

      return true;
    }

    private boolean matchesScenario(
        final Intent intent, final Long recordKey, final UnifiedRecordValue commandValue) {
      // allow other inter-partition commands to continue without waiting for the signal
      if (intent != CommandDistributionIntent.ACKNOWLEDGE) {
        return false;
      }

      // allow other distribution commands to continue early and not wait for the signal
      if (!scenario.matches((CommandDistributionRecordValue) commandValue)) {
        return false;
      }

      return getScenarioKey().map(recordKey::equals).orElse(false);
    }

    private Optional<Long> getScenarioKey() {
      try {
        return Optional.of(signal.get(5000, TimeUnit.MILLISECONDS).getKey());
      } catch (final InterruptedException
          | ExecutionException
          | TimeoutException
          | CancellationException e) {
        // complete the future, let the commands pass, but make sure to fail the test
        if (!signal.isDone()) {
          signal.completeExceptionally(e);
        }
        return Optional.empty();
      }
    }
  }

  @FunctionalInterface
  interface CommandSender {
    Record sendCommand();
  }
}
