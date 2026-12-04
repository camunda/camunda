/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.resource;

import static io.camunda.zeebe.engine.processing.resource.OrphanedProcessDefinitions.assertFullyDeleted;
import static io.camunda.zeebe.engine.processing.resource.OrphanedProcessDefinitions.orphanOnPartitions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.StartEventBuilder;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.record.Assertions;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.BatchOperationIntent;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.DecisionIntent;
import io.camunda.zeebe.protocol.record.intent.DecisionRequirementsIntent;
import io.camunda.zeebe.protocol.record.intent.FormIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.MessageStartEventSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceDeletionIntent;
import io.camunda.zeebe.protocol.record.intent.ResourceIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.CommandDistributionRecordValue;
import io.camunda.zeebe.protocol.record.value.ResourceDeletionRecordValue;
import io.camunda.zeebe.protocol.record.value.ResourceType;
import io.camunda.zeebe.protocol.record.value.deployment.ProcessMetadataValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordStream;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.function.UnaryOperator;
import java.util.stream.IntStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

public class ResourceDeletionMultiPartitionTest {

  private static final int PARTITION_COUNT = 3;
  private static final String DMN_RESOURCE = "/dmn/decision-table.dmn";
  private static final String FORM_RESOURCE = "/form/test-form-1.form";
  private static final String RPA_RESOURCE = "/resource/test-rpa-1.rpa";
  private static final String JOB_TYPE = "task";
  private static final int INSTANCE_PARTITION = 2;

  @Rule public final EngineRule engine = EngineRule.multiplePartition(PARTITION_COUNT);
  @Rule public final TestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldTestDmnLifecycle() {
    // given
    engine.deployment().withXmlClasspathResource(DMN_RESOURCE).deploy();

    final var resourceKey =
        RecordingExporter.decisionRequirementsRecords()
            .withIntent(DecisionRequirementsIntent.CREATED)
            .withDecisionRequirementsId("force_users")
            .getFirst()
            .getKey();

    // when
    engine.resourceDeletion().withResourceKey(resourceKey).delete();

    // then
    assertThat(
            RecordingExporter.records()
                .withPartitionId(1)
                .limitByCount(r -> r.getIntent().equals(CommandDistributionIntent.FINISHED), 2))
        .extracting(
            Record::getIntent,
            Record::getRecordType,
            r ->
                // We want to verify the partition id where the deletion was distributing to and
                // where it was completed. Since only the CommandDistribution records have a
                // value that contains the partition id, we use the partition id the record was
                // written on for the other records.
                r.getValue() instanceof CommandDistributionRecordValue
                    ? ((CommandDistributionRecordValue) r.getValue()).getPartitionId()
                    : r.getPartitionId())
        .containsSubsequence(
            tuple(ResourceDeletionIntent.DELETE, RecordType.COMMAND, 1),
            tuple(DecisionIntent.DELETED, RecordType.EVENT, 1),
            tuple(DecisionRequirementsIntent.DELETED, RecordType.EVENT, 1),
            tuple(ResourceDeletionIntent.DELETED, RecordType.EVENT, 1),
            tuple(CommandDistributionIntent.STARTED, RecordType.EVENT, 1))
        .containsSubsequence(
            tuple(CommandDistributionIntent.DISTRIBUTING, RecordType.EVENT, 2),
            tuple(CommandDistributionIntent.ACKNOWLEDGE, RecordType.COMMAND, 2),
            tuple(CommandDistributionIntent.ACKNOWLEDGED, RecordType.EVENT, 2))
        .containsSubsequence(
            tuple(CommandDistributionIntent.DISTRIBUTING, RecordType.EVENT, 3),
            tuple(CommandDistributionIntent.ACKNOWLEDGE, RecordType.COMMAND, 3),
            tuple(CommandDistributionIntent.ACKNOWLEDGED, RecordType.EVENT, 3))
        .endsWith(tuple(CommandDistributionIntent.FINISHED, RecordType.EVENT, 1));

    for (int partitionId = 2; partitionId <= PARTITION_COUNT; partitionId++) {
      assertThat(
              RecordingExporter.records()
                  .withPartitionId(partitionId)
                  .limit(r -> r.getIntent().equals(ResourceDeletionIntent.DELETED))
                  .toList())
          .extracting(Record::getIntent)
          .endsWith(
              ResourceDeletionIntent.DELETE,
              ResourceDeletionIntent.DELETING,
              DecisionIntent.DELETED,
              DecisionRequirementsIntent.DELETED,
              ResourceDeletionIntent.DELETED);
    }
  }

  @Test
  public void shouldTestBpmnLifecycle() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long resourceKey =
        engine
            .deployment()
            .withXmlResource(Bpmn.createExecutableProcess(processId).startEvent().endEvent().done())
            .deploy()
            .getValue()
            .getProcessesMetadata()
            .getFirst()
            .getProcessDefinitionKey();

    // when
    engine.resourceDeletion().withResourceKey(resourceKey).delete();

    // then
    assertThat(
            RecordingExporter.records()
                .withPartitionId(1)
                .limitByCount(r -> r.getIntent().equals(CommandDistributionIntent.FINISHED), 2))
        .extracting(
            Record::getIntent,
            Record::getRecordType,
            r ->
                // We want to verify the partition id where the deletion was distributing to and
                // where it was completed. Since only the CommandDistribution records have a
                // value that contains the partition id, we use the partition id the record was
                // written on for the other records.
                r.getValue() instanceof CommandDistributionRecordValue
                    ? ((CommandDistributionRecordValue) r.getValue()).getPartitionId()
                    : r.getPartitionId())
        .containsSubsequence(
            tuple(ResourceDeletionIntent.DELETE, RecordType.COMMAND, 1),
            tuple(ProcessIntent.DRAINING, RecordType.EVENT, 1),
            tuple(ProcessIntent.DELETING, RecordType.EVENT, 1),
            tuple(ProcessIntent.DELETED, RecordType.EVENT, 1),
            tuple(ResourceDeletionIntent.DELETED, RecordType.EVENT, 1),
            tuple(CommandDistributionIntent.STARTED, RecordType.EVENT, 1))
        .containsSubsequence(
            tuple(CommandDistributionIntent.DISTRIBUTING, RecordType.EVENT, 2),
            tuple(CommandDistributionIntent.ACKNOWLEDGE, RecordType.COMMAND, 2),
            tuple(CommandDistributionIntent.ACKNOWLEDGED, RecordType.EVENT, 2))
        .containsSubsequence(
            tuple(CommandDistributionIntent.DISTRIBUTING, RecordType.EVENT, 3),
            tuple(CommandDistributionIntent.ACKNOWLEDGE, RecordType.COMMAND, 3),
            tuple(CommandDistributionIntent.ACKNOWLEDGED, RecordType.EVENT, 3))
        .endsWith(tuple(CommandDistributionIntent.FINISHED, RecordType.EVENT, 1));

    for (int partitionId = 2; partitionId <= PARTITION_COUNT; partitionId++) {
      assertThat(
              RecordingExporter.records()
                  .withPartitionId(partitionId)
                  .limit(r -> r.getIntent().equals(ResourceDeletionIntent.DELETED))
                  .toList())
          .extracting(Record::getIntent)
          .endsWith(
              ResourceDeletionIntent.DELETE,
              ResourceDeletionIntent.DELETING,
              ProcessIntent.DRAINING,
              ProcessIntent.DELETING,
              ProcessIntent.DELETED,
              ProcessIntent.DELETE_COMPLETE,
              ResourceDeletionIntent.DELETED);
    }
  }

  @Test
  public void shouldFullyDeleteAcrossAllPartitionsWhenDeletingProcessWithoutInstances() {
    // given - a process with no running instances on any partition
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey =
        engine
            .deployment()
            .withXmlResource(Bpmn.createExecutableProcess(processId).startEvent().endEvent().done())
            .deploy()
            .getValue()
            .getProcessesMetadata()
            .getFirst()
            .getProcessDefinitionKey();

    // when
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();

    // then - every partition drains (immediately, since there are no instances) and reports; the
    // deployment partition clears each report and marks the definition fully deleted exactly once
    assertThat(
            RecordingExporter.processRecords()
                .withIntent(ProcessIntent.DELETE_COMPLETED)
                .withProcessDefinitionKey(processDefinitionKey)
                .withPartitionId(1)
                .limit(PARTITION_COUNT)
                .count())
        .describedAs("each partition's drain report is cleared on the deployment partition")
        .isEqualTo(PARTITION_COUNT);
    assertThat(
            RecordingExporter.processRecords()
                .withIntent(ProcessIntent.FULLY_DELETED)
                .withProcessDefinitionKey(processDefinitionKey)
                .withPartitionId(1)
                .limit(1)
                .count())
        .describedAs("the definition is reported fully deleted exactly once")
        .isEqualTo(1);
  }

  @Test
  public void shouldNotBlockDeploymentsWhenDeletingProcessWithActiveInstanceOnOtherPartition() {
    // given - a process with an active instance stopped at a user task on partition 2 (non-source)
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey =
        engine
            .deployment()
            .withXmlResource(
                Bpmn.createExecutableProcess(processId).startEvent().userTask().endEvent().done())
            .deploy()
            .getValue()
            .getProcessesMetadata()
            .getFirst()
            .getProcessDefinitionKey();

    engine.processInstance().ofBpmnProcessId(processId).onPartition(2).create();
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withPartitionId(2)
        .withProcessDefinitionKey(processDefinitionKey)
        .withElementType(BpmnElementType.PROCESS)
        .await();

    // when - the definition is deleted; distribution to partition 2 gets stuck on the active
    // instance (delete still succeeds on the source partition and returns)
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();

    // and - a deployment is issued afterwards (deploy() awaits full distribution to all partitions)
    final var secondProcessId = Strings.newRandomValidBpmnId();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(secondProcessId).startEvent().endEvent().done())
        .deploy();

    // then - the later deployment still reaches the affected partition 2 (queue not blocked)
    assertThat(
            RecordingExporter.processRecords()
                .withIntent(ProcessIntent.CREATED)
                .withPartitionId(2)
                .withBpmnProcessId(secondProcessId)
                .exists())
        .describedAs("a deployment after the deletion should still reach partition 2")
        .isTrue();

    // and - the resource-deletion distribution itself completes
    assertThat(
            RecordingExporter.commandDistributionRecords()
                .withDistributionValueType(ValueType.RESOURCE_DELETION)
                .withIntent(CommandDistributionIntent.FINISHED)
                .exists())
        .describedAs("RESOURCE_DELETION distribution should finish, not block the DEPLOYMENT queue")
        .isTrue();
  }

  @Test
  public void shouldNotFullyDeleteWhileInstanceStillActiveOnAnotherPartition() {
    // given - a process whose only active instance lives on a non-deployment partition
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deployServiceTaskProcess(processId);
    final long instanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(processId)
            .onPartition(INSTANCE_PARTITION)
            .create();
    awaitJobCreated(instanceKey);

    // when - the definition is deleted; every partition drains, but partition INSTANCE_PARTITION
    // keeps draining because its instance is still active
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();

    // then - the two instance-free partitions report drained and the deployment partition clears
    // them (PARTITION_COUNT - 1 reports)
    RecordingExporter.processRecords()
        .withIntent(ProcessIntent.DELETE_COMPLETED)
        .withProcessDefinitionKey(processDefinitionKey)
        .withPartitionId(1)
        .limit(PARTITION_COUNT - 1)
        .await();

    // and - with one partition still draining its active instance, the definition must NOT be
    // reported fully deleted (FULLY_DELETED requires every seeded partition to have reported)
    assertThat(
            RecordingExporter.<Boolean>expectNoMatchingRecords(
                records ->
                    RecordingExporter.processRecords()
                        .withIntent(ProcessIntent.FULLY_DELETED)
                        .withProcessDefinitionKey(processDefinitionKey)
                        .withPartitionId(1)
                        .exists()))
        .describedAs("FULLY_DELETED must not be emitted while a partition is still draining")
        .isFalse();
  }

  @Test
  public void shouldRejectRetroactiveHistoryDeletionWhileDrainingOnAnotherPartition() {
    // given - a process draining with its only active instance on a non-deployment partition, and
    // the deployment partition already finalized locally (it has no instance of its own)
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deployServiceTaskProcess(processId);
    final long instanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(processId)
            .onPartition(INSTANCE_PARTITION)
            .create();
    awaitJobCreated(instanceKey);
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();
    // wait until only the instance's partition is still draining: the deployment partition has
    // finalized locally (definition gone from its primary storage) but the cluster drain is not
    // done
    RecordingExporter.processRecords()
        .withIntent(ProcessIntent.DELETE_COMPLETED)
        .withProcessDefinitionKey(processDefinitionKey)
        .withPartitionId(1)
        .limit(PARTITION_COUNT - 1)
        .await();

    // when - a history deletion is requested for the locally-gone definition. The service resolves
    // the type from secondary storage, so the command carries PROCESS_DEFINITION as in production.
    final var rejection =
        engine
            .resourceDeletion()
            .withResourceKey(processDefinitionKey)
            .withResourceType(ResourceType.PROCESS_DEFINITION)
            .withResourceId(processId)
            .withDeleteHistory(true)
            .expectRejection()
            .delete();

    // then - rejected as already-being-deleted: the definition is still draining cluster-wide, so
    // the caller is told to wait rather than getting a misleading not-found
    assertThat(rejection.getRejectionType()).isEqualTo(RejectionType.INVALID_STATE);

    // and - no history-deletion batch operation was spawned
    assertThat(
            RecordingExporter.<Boolean>expectNoMatchingRecords(
                records ->
                    RecordingExporter.batchOperationCreationRecords()
                        .withIntent(BatchOperationIntent.CREATE)
                        .exists()))
        .describedAs("no batch operation while still draining on another partition")
        .isFalse();

    // and - the still-active instance on the other partition was not terminated
    assertThat(
            RecordingExporter.<Boolean>expectNoMatchingRecords(
                records ->
                    RecordingExporter.processInstanceRecords(
                            ProcessInstanceIntent.ELEMENT_TERMINATED)
                        .withProcessInstanceKey(instanceKey)
                        .withElementType(BpmnElementType.PROCESS)
                        .exists()))
        .describedAs("an active instance on another partition must not be terminated")
        .isFalse();
  }

  @Test
  public void shouldRetryOnlyOnStillDrainingPartitionWhenDeletingAgain() {
    // given - the deployment partition finalized locally while the instance's partition drains
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deployServiceTaskProcess(processId);
    final long instanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(processId)
            .onPartition(INSTANCE_PARTITION)
            .create();
    awaitJobCreated(instanceKey);
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();
    // wait until all partitions but the draining one completed their deletion
    RecordingExporter.processRecords()
        .withIntent(ProcessIntent.DELETE_COMPLETED)
        .withProcessDefinitionKey(processDefinitionKey)
        .withPartitionId(1)
        .limit(PARTITION_COUNT - 1)
        .toList();

    // when - the definition is deleted again
    final var retry = engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();

    // then - the deployment partition cannot tell a slow drain from a stuck one and accepts it,
    // with the same lifecycle as a regular deletion
    assertThat(
            RecordingExporter.resourceDeletionRecords()
                .withPartitionId(1)
                .withRecordKey(retry.getKey())
                .limit(2)
                .map(Record::getIntent))
        .containsExactly(ResourceDeletionIntent.DELETING, ResourceDeletionIntent.DELETED);

    // and - the retry is distributed only to the partition that still owes a drain report
    assertThat(
            RecordingExporter.commandDistributionRecords()
                .withRecordKey(retry.getKey())
                .limit(r -> r.getIntent() == CommandDistributionIntent.FINISHED)
                .withIntent(CommandDistributionIntent.DISTRIBUTING)
                .map(r -> r.getValue().getPartitionId()))
        .containsExactly(INSTANCE_PARTITION);

    // and - which rejects it, as it is still draining
    Assertions.assertThat(
            RecordingExporter.resourceDeletionRecords(ResourceDeletionIntent.DELETE)
                .onlyCommandRejections()
                .withResourceKey(processDefinitionKey)
                .withPartitionId(INSTANCE_PARTITION)
                .getFirst())
        .hasRejectionType(RejectionType.INVALID_STATE);

    // when - the instance completes
    engine.job().ofInstance(instanceKey).withType(JOB_TYPE).complete();

    // then - the original deletion finishes and the instance was never terminated
    assertFullyDeleted(processDefinitionKey);
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withProcessInstanceKey(instanceKey)
                .withElementType(BpmnElementType.PROCESS)
                .exists())
        .describedAs("the instance must run to completion, not be terminated by the retry")
        .isTrue();
  }

  @Test
  public void shouldAcceptRepeatedDeleteWithoutRedistributingWhileDeploymentPartitionDrains() {
    // given - the deployment partition itself holds the draining copy, because the instance runs
    // there
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deployServiceTaskProcess(processId);
    final long instanceKey =
        engine.processInstance().ofBpmnProcessId(processId).onPartition(1).create();
    awaitJobCreated(instanceKey);
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();
    RecordingExporter.processRecords()
        .withIntent(ProcessIntent.DRAINING)
        .withPartitionId(1)
        .withProcessDefinitionKey(processDefinitionKey)
        .await();

    // when
    final var repeat = engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();

    // then - accepted, and the other partitions are not asked again, they drain from the original
    // distribution
    assertThat(repeat.getKey()).isPositive();
    assertThat(
            RecordingExporter.<Boolean>expectNoMatchingRecords(
                records ->
                    RecordingExporter.commandDistributionRecords()
                        .withRecordKey(repeat.getKey())
                        .withIntent(CommandDistributionIntent.DISTRIBUTING)
                        .exists()))
        .describedAs("a repeat while the deployment partition drains is not redistributed")
        .isFalse();

    // and - the instance is not terminated and the drain completes with it
    engine.job().ofInstance(instanceKey).withType(JOB_TYPE).complete();
    assertFullyDeleted(processDefinitionKey);
  }

  @Test
  public void shouldRecoverOrphanedDeletionOnPendingPartitions() {
    // given - deleted on the deployment partition, but stuck in PENDING_DELETION on the others
    final var metadata = deployOnAllPartitions(Strings.newRandomValidBpmnId());
    final long processDefinitionKey = metadata.getProcessDefinitionKey();
    orphanOnPartitions(engine, metadata, PARTITION_COUNT, 2, 3);

    // when
    final var retry = engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();

    // then - accepted, but the definition is already gone here, so the event only carries what
    // the request sent
    Assertions.assertThat(retry.getValue())
        .hasResourceKey(processDefinitionKey)
        .hasResourceType(ResourceType.UNKNOWN)
        .hasResourceId("")
        .hasTenantId("")
        .isNotDeleteHistory();

    // and - both stuck partitions delete their copy and report back, as FULLY_DELETED is only
    // written once no partition owes a drain report
    assertFullyDeleted(processDefinitionKey);
  }

  @Test
  public void shouldRejectHistoryDeletionForOrphanedPendingPartitions() {
    // given
    final var metadata = deployOnAllPartitions(Strings.newRandomValidBpmnId());
    final long processDefinitionKey = metadata.getProcessDefinitionKey();
    orphanOnPartitions(engine, metadata, PARTITION_COUNT, 2, 3);

    // when - the retry also asks for the history, which a still-draining partition cannot honor
    final var rejection =
        engine
            .resourceDeletion()
            .withResourceKey(processDefinitionKey)
            .withDeleteHistory(true)
            .expectRejection()
            .delete();

    // then
    Assertions.assertThat(rejection).hasRejectionType(RejectionType.INVALID_STATE);

    // and - a plain retry still recovers the definition
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();
    assertFullyDeleted(processDefinitionKey);
  }

  @Test
  public void shouldFullyDeleteAfterActiveInstanceCompletesOnAnotherPartition() {
    // given - a process draining with an active instance on a non-deployment partition
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deployServiceTaskProcess(processId);
    final long instanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(processId)
            .onPartition(INSTANCE_PARTITION)
            .create();
    awaitJobCreated(instanceKey);
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();
    // wait until the affected partition has actually entered DRAINING before completing the
    // instance
    RecordingExporter.processRecords()
        .withIntent(ProcessIntent.DRAINING)
        .withProcessDefinitionKey(processDefinitionKey)
        .withPartitionId(INSTANCE_PARTITION)
        .await();

    // and - the deployment partition emitted a DRAINING event
    final var drainingOnDeploymentPartition =
        RecordingExporter.processRecords()
            .withIntent(ProcessIntent.DRAINING)
            .withProcessDefinitionKey(processDefinitionKey)
            .withPartitionId(1)
            .getFirst();
    assertThat(((ProcessRecord) drainingOnDeploymentPartition.getValue()).getDrainPartitions())
        .describedAs("the deployment partition's DRAINING event records every partition to drain")
        .containsExactlyInAnyOrder(
            IntStream.rangeClosed(1, PARTITION_COUNT).boxed().toArray(Integer[]::new));

    // when - the last active instance completes on its partition, freeing that partition to drain.
    // The job client routes the command to the job key's partition, so it lands on
    // INSTANCE_PARTITION.
    engine.job().ofInstance(instanceKey).withType(JOB_TYPE).complete();

    // then - all partitions' drain reports are cleared on the deployment partition and the
    // definition is reported fully deleted cluster-wide exactly once
    assertThat(
            RecordingExporter.processRecords()
                .withIntent(ProcessIntent.DELETE_COMPLETED)
                .withProcessDefinitionKey(processDefinitionKey)
                .withPartitionId(1)
                .limit(PARTITION_COUNT)
                .count())
        .describedAs("every partition's drain report is cleared on the deployment partition")
        .isEqualTo(PARTITION_COUNT);
    assertThat(
            RecordingExporter.processRecords()
                .withIntent(ProcessIntent.FULLY_DELETED)
                .withProcessDefinitionKey(processDefinitionKey)
                .withPartitionId(1)
                .limit(1)
                .count())
        .describedAs("the definition is reported fully deleted exactly once")
        .isEqualTo(1);
  }

  @Test
  public void shouldTestFormLifecycle() {
    // given
    final var resourceKey =
        engine
            .deployment()
            .withXmlClasspathResource(FORM_RESOURCE)
            .deploy()
            .getValue()
            .getFormMetadata()
            .getFirst()
            .getFormKey();

    // when
    engine.resourceDeletion().withResourceKey(resourceKey).delete();

    // then
    assertThat(
            RecordingExporter.records()
                .withPartitionId(1)
                .limitByCount(r -> r.getIntent().equals(CommandDistributionIntent.FINISHED), 2))
        .extracting(
            Record::getIntent,
            Record::getRecordType,
            r ->
                // We want to verify the partition id where the deletion was distributing to and
                // where it was completed. Since only the CommandDistribution records have a
                // value that contains the partition id, we use the partition id the record was
                // written on for the other records.
                r.getValue() instanceof CommandDistributionRecordValue
                    ? ((CommandDistributionRecordValue) r.getValue()).getPartitionId()
                    : r.getPartitionId())
        .containsSubsequence(
            tuple(ResourceDeletionIntent.DELETE, RecordType.COMMAND, 1),
            tuple(FormIntent.DELETED, RecordType.EVENT, 1),
            tuple(ResourceDeletionIntent.DELETED, RecordType.EVENT, 1),
            tuple(CommandDistributionIntent.STARTED, RecordType.EVENT, 1))
        .containsSubsequence(
            tuple(CommandDistributionIntent.DISTRIBUTING, RecordType.EVENT, 2),
            tuple(CommandDistributionIntent.ACKNOWLEDGE, RecordType.COMMAND, 2),
            tuple(CommandDistributionIntent.ACKNOWLEDGED, RecordType.EVENT, 2))
        .containsSubsequence(
            tuple(CommandDistributionIntent.DISTRIBUTING, RecordType.EVENT, 3),
            tuple(CommandDistributionIntent.ACKNOWLEDGE, RecordType.COMMAND, 3),
            tuple(CommandDistributionIntent.ACKNOWLEDGED, RecordType.EVENT, 3))
        .endsWith(tuple(CommandDistributionIntent.FINISHED, RecordType.EVENT, 1));

    for (int partitionId = 2; partitionId <= PARTITION_COUNT; partitionId++) {
      assertThat(
              RecordingExporter.records()
                  .withPartitionId(partitionId)
                  .limit(r -> r.getIntent().equals(ResourceDeletionIntent.DELETED))
                  .toList())
          .extracting(Record::getIntent)
          .endsWith(
              ResourceDeletionIntent.DELETE,
              ResourceDeletionIntent.DELETING,
              FormIntent.DELETED,
              ResourceDeletionIntent.DELETED);
    }
  }

  @Test
  public void shouldTestResourceLifecycle() {
    // given
    final var resourceKey =
        engine
            .deployment()
            .withJsonClasspathResource(RPA_RESOURCE)
            .deploy()
            .getValue()
            .getResourceMetadata()
            .getFirst()
            .getResourceKey();

    // when
    engine.resourceDeletion().withResourceKey(resourceKey).delete();

    // then
    assertThat(
            RecordingExporter.records()
                .withPartitionId(1)
                .limitByCount(r -> r.getIntent().equals(CommandDistributionIntent.FINISHED), 2))
        .extracting(
            Record::getIntent,
            Record::getRecordType,
            r ->
                // We want to verify the partition id where the deletion was distributing to and
                // where it was completed. Since only the CommandDistribution records have a
                // value that contains the partition id, we use the partition id the record was
                // written on for the other records.
                r.getValue() instanceof CommandDistributionRecordValue
                    ? ((CommandDistributionRecordValue) r.getValue()).getPartitionId()
                    : r.getPartitionId())
        .containsSubsequence(
            tuple(ResourceDeletionIntent.DELETE, RecordType.COMMAND, 1),
            tuple(ResourceIntent.DELETED, RecordType.EVENT, 1),
            tuple(ResourceDeletionIntent.DELETED, RecordType.EVENT, 1),
            tuple(CommandDistributionIntent.STARTED, RecordType.EVENT, 1))
        .containsSubsequence(
            tuple(CommandDistributionIntent.DISTRIBUTING, RecordType.EVENT, 2),
            tuple(CommandDistributionIntent.ACKNOWLEDGE, RecordType.COMMAND, 2),
            tuple(CommandDistributionIntent.ACKNOWLEDGED, RecordType.EVENT, 2))
        .containsSubsequence(
            tuple(CommandDistributionIntent.DISTRIBUTING, RecordType.EVENT, 3),
            tuple(CommandDistributionIntent.ACKNOWLEDGE, RecordType.COMMAND, 3),
            tuple(CommandDistributionIntent.ACKNOWLEDGED, RecordType.EVENT, 3))
        .endsWith(tuple(CommandDistributionIntent.FINISHED, RecordType.EVENT, 1));

    for (int partitionId = 2; partitionId <= PARTITION_COUNT; partitionId++) {
      assertThat(
              RecordingExporter.records()
                  .withPartitionId(partitionId)
                  .limit(r -> r.getIntent().equals(ResourceDeletionIntent.DELETED))
                  .toList())
          .extracting(Record::getIntent)
          .endsWith(
              ResourceDeletionIntent.DELETE,
              ResourceDeletionIntent.DELETING,
              ResourceIntent.DELETED,
              ResourceDeletionIntent.DELETED);
    }
  }

  @Test
  public void shouldCreateTimerOnDeploymentPartitionOnlyWhenDeletingOwner() {
    // given - v2 owns the timer start event
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deployWithStartEvent(processId, "v1", s -> s.timerWithCycle("R/PT1M"));
    final long v2Key = deployWithStartEvent(processId, "v2", s -> s.timerWithCycle("R/PT1M"));

    // when
    engine.resourceDeletion().withResourceKey(v2Key).delete();

    // then - the timer of v1 exists once, on the deployment partition only
    final var deletion = awaitResourceDeletion();
    awaitTimersOnDeploymentPartitionOnly(
        deletion, v1Key, TimerIntent.CREATED, TimerIntent.CANCELED, TimerIntent.CREATED);
    awaitTimersOnDeploymentPartitionOnly(
        deletion, v2Key, TimerIntent.CREATED, TimerIntent.CANCELED);
  }

  @Test
  public void shouldHandOverMessageStartEventOnAllPartitionsWhenDeletingOwner() {
    // given - v2 owns the message start event
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deployWithStartEvent(processId, "v1", s -> s.message(processId + "-msg"));
    final long v2Key = deployWithStartEvent(processId, "v2", s -> s.message(processId + "-msg"));

    // when
    engine.resourceDeletion().withResourceKey(v2Key).delete();

    // then - v1 holds the subscription on every partition, v2 lost it everywhere
    final var deletion = awaitResourceDeletion();
    awaitMessageSubscriptionsOnAllPartitions(
        deletion,
        v1Key,
        MessageStartEventSubscriptionIntent.CREATED,
        MessageStartEventSubscriptionIntent.DELETED,
        MessageStartEventSubscriptionIntent.CREATED);
    awaitMessageSubscriptionsOnAllPartitions(
        deletion,
        v2Key,
        MessageStartEventSubscriptionIntent.CREATED,
        MessageStartEventSubscriptionIntent.DELETED);
  }

  /**
   * Deploys a version with a start event that is configured by the given function, and waits until
   * every partition has it. A different task ID makes a new version of the same process.
   */
  private long deployWithStartEvent(
      final String processId, final String taskId, final UnaryOperator<StartEventBuilder> start) {
    final var process =
        start
            .apply(Bpmn.createExecutableProcess(processId).startEvent())
            .task(taskId)
            .endEvent()
            .done();
    final long processDefinitionKey =
        engine
            .deployment()
            .withXmlResource(process)
            .deploy()
            .getValue()
            .getProcessesMetadata()
            .getFirst()
            .getProcessDefinitionKey();
    for (int partitionId = 2; partitionId <= PARTITION_COUNT; partitionId++) {
      RecordingExporter.processRecords(ProcessIntent.CREATED)
          .withPartitionId(partitionId)
          .withProcessDefinitionKey(processDefinitionKey)
          .await();
    }
    return processDefinitionKey;
  }

  private Record<ResourceDeletionRecordValue> awaitResourceDeletion() {
    return RecordingExporter.resourceDeletionRecords(ResourceDeletionIntent.DELETED)
        .withPartitionId(1)
        .getFirst();
  }

  /**
   * The records a partition wrote while it applied the given deletion: everything up to the next
   * command after its deleted event. Partitions export independently, so there is no point in
   * another partition's log that is known to follow all of them.
   */
  private static RecordStream recordsOfPartition(
      final Record<ResourceDeletionRecordValue> deletion, final int partitionId) {
    final var ownDeletion =
        RecordingExporter.resourceDeletionRecords(ResourceDeletionIntent.DELETED)
            .withPartitionId(partitionId)
            .withRecordKey(deletion.getKey())
            .getFirst();
    return RecordingExporter.records()
        .withPartitionId(partitionId)
        .limit(
            r ->
                r.getPosition() > ownDeletion.getPosition()
                    && r.getRecordType() == RecordType.COMMAND);
  }

  private static void awaitTimersOnDeploymentPartitionOnly(
      final Record<ResourceDeletionRecordValue> deletion,
      final long processDefinitionKey,
      final Intent... intents) {
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      final int partition = partitionId;
      // timers of a definition only exist on the deployment partition
      final Intent[] expected = partition == 1 ? intents : new Intent[0];
      RecordingExporter.await()
          .untilAsserted(
              () ->
                  assertThat(
                          recordsOfPartition(deletion, partition)
                              .timerRecords()
                              .onlyEvents()
                              .withProcessDefinitionKey(processDefinitionKey)
                              .filter(
                                  r ->
                                      r.getIntent() == TimerIntent.CREATED
                                          || r.getIntent() == TimerIntent.CANCELED)
                              .toList())
                      .describedAs("timers of %d on partition %d", processDefinitionKey, partition)
                      .extracting(Record::getIntent)
                      .containsExactly(expected));
    }
  }

  private static void awaitMessageSubscriptionsOnAllPartitions(
      final Record<ResourceDeletionRecordValue> deletion,
      final long processDefinitionKey,
      final Intent... intents) {
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      final int partition = partitionId;
      RecordingExporter.await()
          .untilAsserted(
              () ->
                  assertThat(
                          recordsOfPartition(deletion, partition)
                              .messageStartEventSubscriptionRecords()
                              .onlyEvents()
                              .withProcessDefinitionKey(processDefinitionKey)
                              .withPartitionId(partition)
                              .toList())
                      .describedAs(
                          "message subscriptions of %d on partition %d",
                          processDefinitionKey, partition)
                      .extracting(Record::getIntent)
                      .containsExactly(intents));
    }
  }

  private long deployServiceTaskProcess(final String processId) {
    return engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask("task", t -> t.zeebeJobType(JOB_TYPE))
                .endEvent()
                .done())
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  private ProcessMetadataValue deployOnAllPartitions(final String processId) {
    final var metadata =
        engine
            .deployment()
            .withXmlResource(Bpmn.createExecutableProcess(processId).startEvent().endEvent().done())
            .deploy()
            .getValue()
            .getProcessesMetadata()
            .getFirst();
    IntStream.rangeClosed(2, PARTITION_COUNT)
        .forEach(
            partitionId ->
                RecordingExporter.processRecords()
                    .withIntent(ProcessIntent.CREATED)
                    .withProcessDefinitionKey(metadata.getProcessDefinitionKey())
                    .withPartitionId(partitionId)
                    .await());
    return metadata;
  }

  private void awaitJobCreated(final long processInstanceKey) {
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withType(JOB_TYPE)
        .await();
  }
}
