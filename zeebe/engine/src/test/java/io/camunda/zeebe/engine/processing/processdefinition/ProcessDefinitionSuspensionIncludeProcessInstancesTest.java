/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processdefinition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import io.camunda.search.clients.SearchClientsProxy;
import io.camunda.search.entities.ProcessInstanceEntity;
import io.camunda.search.filter.Operation;
import io.camunda.search.filter.Operator;
import io.camunda.search.filter.ProcessInstanceFilter;
import io.camunda.search.query.ProcessInstanceQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.BatchOperationIntent;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.value.BatchOperationCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.BatchOperationType;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionOutcome;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionResolvedVersionValue;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;
import org.mockito.Mockito;

/**
 * A suspension with {@code includeProcessInstances} creates a batch operation that suspends the
 * running instances, once every partition applied the suspension. The assertions stop at the
 * created batch: running it is covered by the batch operation tests.
 */
public class ProcessDefinitionSuspensionIncludeProcessInstancesTest {

  private static final int PARTITION_COUNT = 3;
  private static final int DEPLOYMENT_PARTITION = 1;
  private static final int OTHER_PARTITION = 2;
  private static final int LAST_PARTITION = 3;
  private static final String JOB_TYPE = "task";

  @Rule public final TestWatcher recordingExporterTestWatcher = new RecordingExporterTestWatcher();

  private final SearchClientsProxy searchClientsProxy = Mockito.mock(SearchClientsProxy.class);

  @Rule
  public final EngineRule engine =
      EngineRule.multiplePartition(PARTITION_COUNT).withSearchClientsProxy(searchClientsProxy);

  /** Moving the clock lets the batch run; it finds no instances. */
  @Before
  public void setUp() {
    when(searchClientsProxy.withSecurityContext(any())).thenReturn(searchClientsProxy);
    when(searchClientsProxy.searchProcessInstances(any(ProcessInstanceQuery.class)))
        .thenReturn(new SearchQueryResult.Builder<ProcessInstanceEntity>().build());
  }

  @Test
  public void shouldCreateSuspendBatchAfterAllPartitionsSuspended() {
    // given
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .withIncludeProcessInstances(true)
            .suspend();

    // then
    final long batchOperationKey = suspended.getValue().getBatchOperationKey();
    assertThat(batchOperationKey).isPositive();
    final var created = batchCreated(batchOperationKey);
    assertThat(created.getPartitionId()).isEqualTo(DEPLOYMENT_PARTITION);
    assertThat(created.getValue().getBatchOperationType())
        .isEqualTo(BatchOperationType.SUSPEND_PROCESS_INSTANCE);

    final var create = batchCreateCommandOnDeploymentPartition(batchOperationKey);
    final var finish =
        RecordingExporter.commandDistributionRecords(CommandDistributionIntent.FINISH)
            .withPartitionId(DEPLOYMENT_PARTITION)
            .withRecordKey(suspended.getKey())
            .getFirst();
    assertThat(create.getPosition()).isGreaterThan(finish.getPosition());
    for (int partitionId = 2; partitionId <= PARTITION_COUNT; partitionId++) {
      // the other partition applies the suspension in the same step it acknowledges it
      assertThat(
              RecordingExporter.processRecords(ProcessIntent.SUSPENDED)
                  .withPartitionId(partitionId)
                  .withProcessDefinitionKey(processDefinitionKey)
                  .exists())
          .isTrue();
      assertThat(create.getPosition())
          .describedAs("batch created after partition %d acknowledged", partitionId)
          .isGreaterThan(acknowledgedOnDeploymentPartition(suspended.getKey(), partitionId));
    }
    assertCreatedOnceOnDeploymentPartition(batchOperationKey);
  }

  @Test
  public void shouldFilterAllVersionsBatchByKeysAndProcessId() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long firstVersionKey = deploy(processId);
    final long secondVersionKey = deploy(processId, "v2");

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(processId)
            .withIncludeProcessInstances(true)
            .suspend();

    // then
    assertFilteredByKeysOfProcessId(
        filterOf(batchCreated(suspended.getValue().getBatchOperationKey())),
        processId,
        firstVersionKey,
        secondVersionKey);
  }

  @Test
  public void shouldIncludeDrainingVersionsInSuspendBatch() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long firstVersionKey = deployWithServiceTask(processId);
    final long secondVersionKey = deploy(processId, "v2");
    drain(processId, firstVersionKey);

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(processId)
            .withIncludeProcessInstances(true)
            .suspend();

    // then
    assertThat(suspended.getValue().getResolvedVersions())
        .filteredOn(version -> version.getProcessDefinitionKey() == firstVersionKey)
        .extracting(ProcessDefinitionSuspensionResolvedVersionValue::getOutcome)
        .containsExactly(ProcessDefinitionSuspensionOutcome.DRAINING);
    assertFilteredByKeysOfProcessId(
        filterOf(batchCreated(suspended.getValue().getBatchOperationKey())),
        processId,
        firstVersionKey,
        secondVersionKey);
  }

  @Test
  public void shouldCreateSuspendBatchWhenOnlyDrainingVersionsResolve() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deployWithServiceTask(processId);
    drain(processId, processDefinitionKey);

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(processId)
            .withIncludeProcessInstances(true)
            .suspend();

    // then
    assertThat(suspended.getValue().getResolvedVersions())
        .extracting(ProcessDefinitionSuspensionResolvedVersionValue::getOutcome)
        .containsExactly(ProcessDefinitionSuspensionOutcome.DRAINING);
    final long batchOperationKey = suspended.getValue().getBatchOperationKey();
    assertThat(batchOperationKey).isPositive();
    assertFilteredByKeysOfProcessId(
        filterOf(batchCreated(batchOperationKey)), processId, processDefinitionKey);
  }

  @Test
  public void shouldLeaveOutVersionsDeployedAfterRequestIsProcessed() {
    // given - the suspension sent to the other partition is lost, so the batch waits for it
    final var processId = Strings.newRandomValidBpmnId();
    final long firstVersionKey = deploy(processId);
    final long secondVersionKey = deploy(processId, "v2");
    final var dropped = new AtomicBoolean();
    engine.interceptInterPartitionCommands(
        (receiver, valueType, intent, key, command) ->
            receiver != OTHER_PARTITION
                || valueType != ValueType.PROCESS_DEFINITION_SUSPENSION
                || !dropped.compareAndSet(false, true));
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(processId)
            .withIncludeProcessInstances(true)
            .suspend();
    final long batchOperationKey = suspended.getValue().getBatchOperationKey();
    acknowledgedOnDeploymentPartition(suspended.getKey(), LAST_PARTITION);

    // when - a new version is deployed before the batch is created; its distribution queues
    // behind the lost suspension, so only the deployment partition has it yet
    final long thirdVersionKey =
        engine
            .deployment()
            .withXmlResource(
                Bpmn.createExecutableProcess(processId).startEvent().task("v3").endEvent().done())
            .expectCreated()
            .deploy()
            .getValue()
            .getProcessesMetadata()
            .getFirst()
            .getProcessDefinitionKey();
    resendUntilAppliedOnOtherPartition(List.of(suspended.getKey()));

    // then
    final var thirdVersionCreated =
        RecordingExporter.processRecords(ProcessIntent.CREATED)
            .withPartitionId(DEPLOYMENT_PARTITION)
            .withProcessDefinitionKey(thirdVersionKey)
            .getFirst();
    assertThat(batchCreateCommandOnDeploymentPartition(batchOperationKey).getPosition())
        .isGreaterThan(thirdVersionCreated.getPosition());
    assertFilteredByKeysOfProcessId(
        filterOf(batchCreated(batchOperationKey)), processId, firstVersionKey, secondVersionKey);
  }

  @Test
  public void shouldFilterSingleVersionBatchByKey() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    deploy(processId);
    final long secondVersionKey = deploy(processId, "v2");

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(processId)
            .withVersion(2)
            .withIncludeProcessInstances(true)
            .suspend();

    // then
    final var filter = filterOf(batchCreated(suspended.getValue().getBatchOperationKey()));
    assertThat(filter.processDefinitionKeyOperations())
        .containsExactly(Operation.in(List.of(secondVersionKey)));
    assertThat(filter.processDefinitionIdOperations()).isNullOrEmpty();
  }

  /**
   * Once the deployment partition finished its part of the deletion, it no longer knows the
   * version, but the version's instances on other partitions must still be in the batch.
   */
  @Test
  public void shouldIncludeVersionDeletedOnDeploymentPartitionInSuspendBatch() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long firstVersionKey = deployWithServiceTask(processId);
    final long secondVersionKey = deploy(processId, "v2");
    drainOnlyOnOtherPartition(processId, 1, firstVersionKey);

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(processId)
            .withIncludeProcessInstances(true)
            .suspend();

    // then
    assertThat(suspended.getValue().getResolvedVersions())
        .extracting(ProcessDefinitionSuspensionResolvedVersionValue::getProcessDefinitionKey)
        .containsExactly(secondVersionKey);
    assertFilteredByKeysOfProcessId(
        filterOf(batchCreated(suspended.getValue().getBatchOperationKey())),
        processId,
        firstVersionKey,
        secondVersionKey);
  }

  @Test
  public void shouldIncludeVersionDeletedOnDeploymentPartitionInResumeBatch() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long firstVersionKey = deployWithServiceTask(processId);
    final long secondVersionKey = deploy(processId, "v2");
    drainOnlyOnOtherPartition(processId, 1, firstVersionKey);

    // when
    final var resumed =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(processId)
            .withIncludeProcessInstances(true)
            .resume();

    // then
    assertThat(resumed.getValue().getResolvedVersions())
        .extracting(ProcessDefinitionSuspensionResolvedVersionValue::getProcessDefinitionKey)
        .containsExactly(secondVersionKey);
    assertFilteredByKeysOfProcessId(
        filterOf(batchCreated(resumed.getValue().getBatchOperationKey())),
        processId,
        firstVersionKey,
        secondVersionKey);
  }

  @Test
  public void shouldLeaveOutDrainingVersionsOfOtherProcesses() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deploy(processId);
    final var otherProcessId = Strings.newRandomValidBpmnId();
    drain(otherProcessId, deployWithServiceTask(otherProcessId));

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(processId)
            .withIncludeProcessInstances(true)
            .suspend();

    // then
    assertFilteredByKeysOfProcessId(
        filterOf(batchCreated(suspended.getValue().getBatchOperationKey())),
        processId,
        processDefinitionKey);
  }

  @Test
  public void shouldIncludeDrainingVersionsInResumeBatch() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long firstVersionKey = deployWithServiceTask(processId);
    final long secondVersionKey = deploy(processId, "v2");
    drain(processId, firstVersionKey);

    // when
    final var resumed =
        engine
            .processDefinitionSuspension()
            .withBpmnProcessId(processId)
            .withIncludeProcessInstances(true)
            .resume();

    // then
    assertThat(resumed.getValue().getResolvedVersions())
        .filteredOn(version -> version.getProcessDefinitionKey() == firstVersionKey)
        .extracting(ProcessDefinitionSuspensionResolvedVersionValue::getOutcome)
        .containsExactly(ProcessDefinitionSuspensionOutcome.DRAINING);
    assertFilteredByKeysOfProcessId(
        filterOf(batchCreated(resumed.getValue().getBatchOperationKey())),
        processId,
        firstVersionKey,
        secondVersionKey);
  }

  @Test
  public void shouldStillDistributeSuspendWhenAlreadySuspended() {
    // given
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());
    assertDistributionFinished(
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .suspend());

    // when
    final var suspendedAgain =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .withIncludeProcessInstances(true)
            .suspend();

    // then
    assertDistributionFinished(suspendedAgain);
    final var created = batchCreated(suspendedAgain.getValue().getBatchOperationKey());
    assertThat(filterOf(created).processDefinitionKeyOperations())
        .containsExactly(Operation.in(List.of(processDefinitionKey)));
  }

  @Test
  public void shouldCreateSuspendBatchOnlyAfterEarlierSuspensionIsApplied() {
    // given - the first suspension sent to the other partition is lost
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());
    final var dropped = new AtomicBoolean();
    engine.interceptInterPartitionCommands(
        (receiver, valueType, intent, key, command) ->
            receiver != OTHER_PARTITION
                || valueType != ValueType.PROCESS_DEFINITION_SUSPENSION
                || !dropped.compareAndSet(false, true));
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .suspend();

    // when - suspended again, nothing changes on the deployment partition
    final var suspendedAgain =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .withIncludeProcessInstances(true)
            .suspend();

    // then - the request waits in the queue behind the lost suspension
    final long batchOperationKey = suspendedAgain.getValue().getBatchOperationKey();
    assertThat(batchOperationKey).isPositive();
    acknowledgedOnDeploymentPartition(suspendedAgain.getKey(), LAST_PARTITION);
    assertThat(RecordingExporter.getRecords())
        .noneMatch(r -> r.getValueType() == ValueType.BATCH_OPERATION_CREATION);

    // when - the lost suspension is sent again
    resendUntilAppliedOnOtherPartition(List.of(suspended.getKey(), suspendedAgain.getKey()));

    // then - the batch comes after the other partition applied the earlier suspension
    final var create = batchCreateCommandOnDeploymentPartition(batchOperationKey);
    assertThat(create.getPosition())
        .isGreaterThan(acknowledgedOnDeploymentPartition(suspended.getKey(), OTHER_PARTITION))
        .isGreaterThan(acknowledgedOnDeploymentPartition(suspendedAgain.getKey(), OTHER_PARTITION));
  }

  @Test
  public void shouldCreateSuspendBatchAfterRestartBeforeFinish() {
    // given - every partition applied the suspension, but the last acknowledgement is lost
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());
    engine.interceptInterPartitionCommands(
        (receiver, valueType, intent, key, command) ->
            !(intent == CommandDistributionIntent.ACKNOWLEDGE
                && command instanceof final CommandDistributionRecord acknowledgement
                && acknowledgement.getValueType() == ValueType.PROCESS_DEFINITION_SUSPENSION
                && acknowledgement.getPartitionId() == LAST_PARTITION));
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .withIncludeProcessInstances(true)
            .suspend();
    final long batchOperationKey = suspended.getValue().getBatchOperationKey();
    acknowledgedOnDeploymentPartition(suspended.getKey(), OTHER_PARTITION);
    RecordingExporter.processRecords(ProcessIntent.SUSPENDED)
        .withPartitionId(LAST_PARTITION)
        .withProcessDefinitionKey(processDefinitionKey)
        .await();

    // when - the restart also stops dropping the acknowledgement
    engine.stop();
    engine.start();
    RecordingExporter.await()
        .untilAsserted(
            () -> {
              engine
                  .getClock()
                  .addTime(EngineConfiguration.DEFAULT_COMMAND_REDISTRIBUTION_INTERVAL);
              assertThat(
                      RecordingExporter.getRecords().stream()
                          .anyMatch(
                              r ->
                                  r.getIntent() == BatchOperationIntent.CREATED
                                      && r.getKey() == batchOperationKey))
                  .isTrue();
            });

    // then
    assertCreatedOnceOnDeploymentPartition(batchOperationKey);
  }

  @Test
  public void shouldCreateResumeBatchAfterAllPartitionsResumed() {
    // given
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());
    assertDistributionFinished(
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .suspend());

    // when
    final var resumed =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .withIncludeProcessInstances(true)
            .resume();

    // then
    final long batchOperationKey = resumed.getValue().getBatchOperationKey();
    assertThat(batchOperationKey).isPositive();
    final var created = batchCreated(batchOperationKey);
    assertThat(created.getValue().getBatchOperationType())
        .isEqualTo(BatchOperationType.RESUME_PROCESS_INSTANCE);
    assertThat(filterOf(created).processDefinitionKeyOperations())
        .containsExactly(Operation.in(List.of(processDefinitionKey)));

    final var create = batchCreateCommandOnDeploymentPartition(batchOperationKey);
    final var finish =
        RecordingExporter.commandDistributionRecords(CommandDistributionIntent.FINISH)
            .withPartitionId(DEPLOYMENT_PARTITION)
            .withRecordKey(resumed.getKey())
            .getFirst();
    assertThat(create.getPosition()).isGreaterThan(finish.getPosition());
    assertCreatedOnceOnDeploymentPartition(batchOperationKey);
  }

  @Test
  public void shouldStillDistributeResumeWhenAlreadyResumed() {
    // given
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());

    // when
    final var resumed =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .withIncludeProcessInstances(true)
            .resume();

    // then
    assertDistributionFinished(resumed);
    final var created = batchCreated(resumed.getValue().getBatchOperationKey());
    assertThat(created.getValue().getBatchOperationType())
        .isEqualTo(BatchOperationType.RESUME_PROCESS_INSTANCE);
    assertThat(filterOf(created).processDefinitionKeyOperations())
        .containsExactly(Operation.in(List.of(processDefinitionKey)));
  }

  @Test
  public void shouldNotCreateSuspendBatchWithoutFlag() {
    // given
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .suspend();

    // then - a batch would be created before the distribution is marked completed
    assertThat(suspended.getValue().getBatchOperationKey()).isEqualTo(-1);
    assertThat(
            RecordingExporter.records()
                .withPartitionId(DEPLOYMENT_PARTITION)
                .limit(
                    r ->
                        r.getIntent() == CommandDistributionIntent.COMPLETED
                            && r.getKey() == suspended.getKey()))
        .noneMatch(r -> r.getValueType() == ValueType.BATCH_OPERATION_CREATION);
  }

  @Test
  public void shouldNotReissueSuspendBatchKeyAfterRestart() {
    // given - the batch key is only in the request until the batch is created, which waits for
    // acknowledgements that never arrive. The version is already suspended, so the request writes
    // no event with a later key and the request key is the highest key in the log.
    final String otherProcessId = Strings.newRandomValidBpmnId();
    deploy(otherProcessId);
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());
    assertDistributionFinished(
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .suspend());
    engine.interceptInterPartitionCommands(
        (receiver, valueType, intent, key, command) ->
            !(intent == CommandDistributionIntent.ACKNOWLEDGE
                && command instanceof final CommandDistributionRecord acknowledgement
                && acknowledgement.getValueType() == ValueType.PROCESS_DEFINITION_SUSPENSION));
    final long batchOperationKey =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .withIncludeProcessInstances(true)
            .suspend()
            .getValue()
            .getBatchOperationKey();

    // when - the restart restores the key generator from the log; the new instance takes new keys
    engine.stop();
    engine.start();
    engine
        .processInstance()
        .ofBpmnProcessId(otherProcessId)
        .onPartition(DEPLOYMENT_PARTITION)
        .create();

    // then - the batch isn't created yet, so no record may carry its key
    assertThat(RecordingExporter.getRecords()).noneMatch(r -> r.getKey() == batchOperationKey);
  }

  private long deploy(final String processId) {
    return deploy(processId, "task");
  }

  /** A different element ID makes a new version of the same process. */
  private long deploy(final String processId, final String elementId) {
    return deploy(
        Bpmn.createExecutableProcess(processId).startEvent().task(elementId).endEvent().done());
  }

  /** Instances wait at the service task, so the version can be kept draining. */
  private long deployWithServiceTask(final String processId) {
    return deploy(
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", t -> t.zeebeJobType(JOB_TYPE))
            .endEvent()
            .done());
  }

  private long deploy(final BpmnModelInstance process) {
    return engine
        .deployment()
        .withXmlResource(process)
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  /** A deleted definition keeps draining while it still has a running instance. */
  private void drain(final String processId, final long processDefinitionKey) {
    final long processInstanceKey =
        engine.processInstance().ofBpmnProcessId(processId).withVersion(1).create();
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();
    RecordingExporter.processRecords(ProcessIntent.DRAINING)
        .withPartitionId(DEPLOYMENT_PARTITION)
        .withProcessDefinitionKey(processDefinitionKey)
        .await();
  }

  /**
   * A deleted definition whose only running instance is on another partition: the deployment
   * partition finishes its part of the deletion right away, while the other partition keeps
   * draining.
   */
  private void drainOnlyOnOtherPartition(
      final String processId, final int version, final long processDefinitionKey) {
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVersion(version)
            .onPartition(OTHER_PARTITION)
            .create();
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    engine.resourceDeletion().withResourceKey(processDefinitionKey).delete();
    RecordingExporter.processRecords(ProcessIntent.DELETED)
        .withPartitionId(DEPLOYMENT_PARTITION)
        .withProcessDefinitionKey(processDefinitionKey)
        .await();
  }

  private static void assertFilteredByKeysOfProcessId(
      final ProcessInstanceFilter filter,
      final String processId,
      final Long... processDefinitionKeys) {
    assertThat(filter.processDefinitionKeyOperations())
        .singleElement()
        .satisfies(
            operation -> {
              assertThat(operation.operator()).isEqualTo(Operator.IN);
              assertThat(operation.values()).containsExactlyInAnyOrder(processDefinitionKeys);
            });
    assertThat(filter.processDefinitionIdOperations()).containsExactly(Operation.eq(processId));
    assertThat(filter.processDefinitionVersionOperations()).isNullOrEmpty();
    assertThat(filter.tenantIdOperations())
        .containsExactly(Operation.eq(TenantOwned.DEFAULT_TENANT_IDENTIFIER));
  }

  private static Record<BatchOperationCreationRecordValue> batchCreated(
      final long batchOperationKey) {
    return RecordingExporter.batchOperationCreationRecords(BatchOperationIntent.CREATED)
        .withPartitionId(DEPLOYMENT_PARTITION)
        .withBatchOperationKey(batchOperationKey)
        .getFirst();
  }

  private static Record<BatchOperationCreationRecordValue> batchCreateCommandOnDeploymentPartition(
      final long batchOperationKey) {
    return RecordingExporter.batchOperationCreationRecords(BatchOperationIntent.CREATE)
        .withPartitionId(DEPLOYMENT_PARTITION)
        .withBatchOperationKey(batchOperationKey)
        .getFirst();
  }

  private static ProcessInstanceFilter filterOf(
      final Record<BatchOperationCreationRecordValue> batch) {
    return MsgPackConverter.convertToObject(
        new UnsafeBuffer(MsgPackConverter.convertToMsgPack(batch.getValue().getEntityFilter())),
        ProcessInstanceFilter.class);
  }

  /**
   * The position of the event with which the deployment partition recorded the acknowledgement of
   * the given partition.
   */
  private static long acknowledgedOnDeploymentPartition(
      final long distributionKey, final int partitionId) {
    return RecordingExporter.commandDistributionRecords(CommandDistributionIntent.ACKNOWLEDGED)
        .withPartitionId(DEPLOYMENT_PARTITION)
        .withRecordKey(distributionKey)
        .filter(r -> r.getValue().getPartitionId() == partitionId)
        .getFirst()
        .getPosition();
  }

  /**
   * Once the batch operation distributed itself, the deployment partition holds exactly one {@code
   * CREATE} command for it.
   */
  private static void assertCreatedOnceOnDeploymentPartition(final long batchOperationKey) {
    RecordingExporter.commandDistributionRecords(CommandDistributionIntent.FINISHED)
        .withPartitionId(DEPLOYMENT_PARTITION)
        .withRecordKey(batchOperationKey)
        .await();
    final var batchRecords =
        RecordingExporter.getRecords().stream()
            .filter(r -> r.getValueType() == ValueType.BATCH_OPERATION_CREATION)
            .filter(
                r ->
                    ((BatchOperationCreationRecordValue) r.getValue()).getBatchOperationKey()
                        == batchOperationKey)
            .toList();
    assertThat(
            batchRecords.stream()
                .filter(r -> r.getPartitionId() == DEPLOYMENT_PARTITION)
                .filter(r -> r.getRecordType() == RecordType.COMMAND)
                .filter(r -> r.getIntent() == BatchOperationIntent.CREATE)
                .map(Record::getPosition)
                .distinct())
        .hasSize(1);
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      final int partition = partitionId;
      assertThat(
              batchRecords.stream()
                  .filter(r -> r.getPartitionId() == partition)
                  .filter(r -> r.getIntent() == BatchOperationIntent.CREATED)
                  .map(Record::getPosition)
                  .distinct())
          .describedAs("batch operations created on partition %d", partition)
          .hasSize(1);
    }
  }

  private static void assertDistributionFinished(
      final Record<ProcessDefinitionSuspensionRecordValue> requestEvent) {
    assertThat(
            RecordingExporter.commandDistributionRecords(CommandDistributionIntent.FINISHED)
                .withPartitionId(DEPLOYMENT_PARTITION)
                .withRecordKey(requestEvent.getKey())
                .exists())
        .describedAs("the distribution of %s finished", requestEvent.getIntent())
        .isTrue();
  }

  /**
   * Moves time forward until the other partition has applied the distributed commands with the
   * given keys, so that a lost command is sent again.
   */
  private void resendUntilAppliedOnOtherPartition(final List<Long> keys) {
    RecordingExporter.await()
        .untilAsserted(
            () -> {
              engine
                  .getClock()
                  .addTime(EngineConfiguration.DEFAULT_COMMAND_REDISTRIBUTION_INTERVAL);
              assertThat(
                      RecordingExporter.processDefinitionSuspensionRecords(
                              ProcessDefinitionSuspensionIntent.SUSPENDED)
                          .withPartitionId(OTHER_PARTITION)
                          .filter(event -> keys.contains(event.getKey()))
                          .limit(keys.size())
                          .count())
                  .isEqualTo(keys.size());
            });
  }
}
