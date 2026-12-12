/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.resource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.value.CommandDistributionRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

/**
 * Process definition deletion completes its distribution only once every partition drained the
 * definition's instances: draining partitions defer their share of the deletion and complete it
 * with their last instance, and the completed distribution marks the definition fully deleted.
 */
public class ProcessDefinitionDeletionDeferredCompletionTest {

  private static final int PARTITION_COUNT = 3;
  private static final int OTHER_PARTITION = 2;
  private static final String JOB_TYPE = "task";

  @Rule public final EngineRule engine = EngineRule.multiplePartition(PARTITION_COUNT);
  @Rule public final TestWatcher watcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldFullyDeleteOnlyOnceTheLastDrainingPartitionCompleted() {
    // given - instances on the deployment partition and on another partition
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deploy(processId);
    final long ownInstanceKey = createInstanceOnPartition(processId, 1);
    final long otherInstanceKey = createInstanceOnPartition(processId, OTHER_PARTITION);
    final long distributionKey = delete(processDefinitionKey);
    awaitDistributionEvent(distributionKey, CommandDistributionIntent.FINISHED);

    // when - the deployment partition drains first, then the other partition
    completeJob(ownInstanceKey);
    awaitPartitionCompleted(distributionKey, 1);
    completeJob(otherInstanceKey);

    // then
    assertThat(
            RecordingExporter.commandDistributionRecords()
                .withPartitionId(1)
                .withRecordKey(distributionKey)
                .limit(r -> r.getIntent() == CommandDistributionIntent.COMPLETED)
                .onlyEvents())
        .extracting(Record::getIntent, r -> r.getValue().getPartitionId())
        .containsSubsequence(
            tuple(CommandDistributionIntent.COMPLETION_DEFERRED, 1),
            tuple(CommandDistributionIntent.FINISHED, 1),
            tuple(CommandDistributionIntent.PARTITION_COMPLETED, 1),
            tuple(CommandDistributionIntent.PARTITION_COMPLETED, OTHER_PARTITION),
            tuple(CommandDistributionIntent.COMPLETED, 1));
    assertThat(acknowledgementOf(distributionKey, OTHER_PARTITION).isCompletionDeferred()).isTrue();
    assertThat(acknowledgementOf(distributionKey, 3).isCompletionDeferred()).isFalse();
    assertFullyDeletedOnceBy(processDefinitionKey, distributionKey);
  }

  @Test
  public void shouldFullyDeleteOnceWhenDeletedAgainWhileDraining() {
    // given
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deploy(processId);
    final long ownInstanceKey = createInstanceOnPartition(processId, 1);
    final long otherInstanceKey = createInstanceOnPartition(processId, OTHER_PARTITION);
    final long distributionKey = delete(processDefinitionKey);
    awaitDistributionEvent(distributionKey, CommandDistributionIntent.FINISHED);

    // when
    final long repeatKey = delete(processDefinitionKey);
    completeJob(ownInstanceKey);
    completeJob(otherInstanceKey);

    // then - the repeat starts no distribution of its own; the first one completes once
    assertFullyDeletedOnceBy(processDefinitionKey, distributionKey);
    assertThat(repeatKey).isNotEqualTo(distributionKey);
    assertThat(
            RecordingExporter.commandDistributionRecords()
                .withPartitionId(1)
                .limit(
                    r ->
                        r.getIntent() == CommandDistributionIntent.COMPLETED
                            && r.getKey() == distributionKey)
                .withIntent(CommandDistributionIntent.STARTED)
                .withDistributionValueType(ValueType.RESOURCE_DELETION))
        .extracting(Record::getKey)
        .containsExactly(distributionKey);
  }

  @Test
  public void shouldCompleteWhenTheRetriedAcknowledgementOvertakesTheFirstOne() {
    // given - the other partition's first acknowledgement is held back
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deploy(processId);
    final long otherInstanceKey = createInstanceOnPartition(processId, OTHER_PARTITION);
    final var heldBack = new AtomicReference<CommandDistributionRecord>();
    engine.interceptInterPartitionCommands(
        (receiver, valueType, intent, key, command) ->
            !(isDeletionAcknowledgementFromOtherPartition(intent, command)
                && heldBack.compareAndSet(null, copy((CommandDistributionRecord) command))));
    final long distributionKey = delete(processDefinitionKey);

    // when - the distribution is retried, the retry's acknowledgement arrives, and only then the
    // first one
    resendUntilAcknowledged(distributionKey, OTHER_PARTITION);
    engine.writeRecords(
        RecordToWrite.command()
            .key(distributionKey)
            .commandDistribution(CommandDistributionIntent.ACKNOWLEDGE, heldBack.get()));
    completeJob(otherInstanceKey);

    // then - the retry acknowledged the deferral the first delivery made, and the late first
    // acknowledgement is rejected without completing anything
    assertThat(acknowledgementOf(distributionKey, OTHER_PARTITION).isCompletionDeferred()).isTrue();
    assertThat(heldBack.get().isCompletionDeferred()).isTrue();
    assertThat(
            RecordingExporter.commandDistributionRecords(CommandDistributionIntent.ACKNOWLEDGE)
                .onlyCommandRejections()
                .withRecordKey(distributionKey)
                .getFirst()
                .getRejectionType())
        .isEqualTo(RejectionType.NOT_FOUND);
    assertFullyDeletedOnceBy(processDefinitionKey, distributionKey);
  }

  @Test
  public void shouldCompleteWhenTheDrainReportOvertakesTheAcknowledgement() {
    // given - the other partition's acknowledgement is lost
    final var processId = Strings.newRandomValidBpmnId();
    final long processDefinitionKey = deploy(processId);
    final long otherInstanceKey = createInstanceOnPartition(processId, OTHER_PARTITION);
    final var dropped = new AtomicReference<CommandDistributionRecord>();
    engine.interceptInterPartitionCommands(
        (receiver, valueType, intent, key, command) ->
            !(isDeletionAcknowledgementFromOtherPartition(intent, command)
                && dropped.compareAndSet(null, copy((CommandDistributionRecord) command))));
    final long distributionKey = delete(processDefinitionKey);
    RecordingExporter.commandDistributionRecords(CommandDistributionIntent.COMPLETION_DEFERRED)
        .withPartitionId(OTHER_PARTITION)
        .withRecordKey(distributionKey)
        .await();

    // when - the other partition drains before its acknowledgement is sent again
    completeJob(otherInstanceKey);

    // then - the drain report acknowledges the partition as deferred and completes the deletion
    assertThat(
            RecordingExporter.commandDistributionRecords()
                .withPartitionId(1)
                .withRecordKey(distributionKey)
                .limit(r -> r.getIntent() == CommandDistributionIntent.COMPLETED)
                .onlyEvents()
                .filter(r -> r.getValue().getPartitionId() == OTHER_PARTITION))
        .extracting(Record::getIntent, r -> r.getValue().isCompletionDeferred())
        .containsSubsequence(
            tuple(CommandDistributionIntent.ACKNOWLEDGED, true),
            tuple(CommandDistributionIntent.PARTITION_COMPLETED, false));
    assertFullyDeletedOnceBy(processDefinitionKey, distributionKey);
  }

  private static boolean isDeletionAcknowledgementFromOtherPartition(
      final Intent intent, final Object command) {
    return intent == CommandDistributionIntent.ACKNOWLEDGE
        && command instanceof final CommandDistributionRecord ack
        && ack.getValueType() == ValueType.RESOURCE_DELETION
        && ack.getPartitionId() == OTHER_PARTITION;
  }

  private static CommandDistributionRecord copy(final CommandDistributionRecord record) {
    final var copy = new CommandDistributionRecord();
    copy.copyFrom(record);
    return copy;
  }

  private long deploy(final String processId) {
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

  private long createInstanceOnPartition(final String processId, final int partitionId) {
    final long processInstanceKey =
        engine.processInstance().ofBpmnProcessId(processId).onPartition(partitionId).create();
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();
    return processInstanceKey;
  }

  private void completeJob(final long processInstanceKey) {
    engine.job().ofInstance(processInstanceKey).withType(JOB_TYPE).complete();
  }

  /** Returns the deletion's key, which is also the key of its distribution. */
  private long delete(final long processDefinitionKey) {
    return engine.resourceDeletion().withResourceKey(processDefinitionKey).delete().getKey();
  }

  private void resendUntilAcknowledged(final long distributionKey, final int partitionId) {
    RecordingExporter.await()
        .untilAsserted(
            () -> {
              engine
                  .getClock()
                  .addTime(EngineConfiguration.DEFAULT_COMMAND_REDISTRIBUTION_INTERVAL);
              assertThat(
                      RecordingExporter.commandDistributionRecords(
                              CommandDistributionIntent.ACKNOWLEDGED)
                          .withRecordKey(distributionKey)
                          .withDistributionPartitionId(partitionId)
                          .exists())
                  .isTrue();
            });
  }

  private static void awaitDistributionEvent(
      final long distributionKey, final CommandDistributionIntent intent) {
    RecordingExporter.commandDistributionRecords(intent)
        .withPartitionId(1)
        .withRecordKey(distributionKey)
        .await();
  }

  private static void awaitPartitionCompleted(final long distributionKey, final int partitionId) {
    RecordingExporter.commandDistributionRecords(CommandDistributionIntent.PARTITION_COMPLETED)
        .withRecordKey(distributionKey)
        .withDistributionPartitionId(partitionId)
        .await();
  }

  private static CommandDistributionRecordValue acknowledgementOf(
      final long distributionKey, final int partitionId) {
    return RecordingExporter.commandDistributionRecords(CommandDistributionIntent.ACKNOWLEDGED)
        .withRecordKey(distributionKey)
        .withDistributionPartitionId(partitionId)
        .getFirst()
        .getValue();
  }

  /**
   * The completed distribution marks the definition fully deleted, exactly once: no second
   * FULLY_DELETED precedes a deployment made afterwards.
   */
  private void assertFullyDeletedOnceBy(
      final long processDefinitionKey, final long distributionKey) {
    RecordingExporter.processRecords(ProcessIntent.FULLY_DELETED)
        .withProcessDefinitionKey(processDefinitionKey)
        .await();
    final long laterProcessDefinitionKey = deploy(Strings.newRandomValidBpmnId());
    assertThat(
            RecordingExporter.records()
                .withPartitionId(1)
                .limit(
                    r ->
                        r.getIntent() == ProcessIntent.CREATED
                            && r.getKey() == laterProcessDefinitionKey)
                .filter(
                    r ->
                        r.getValueType() == ValueType.PROCESS
                            && r.getRecordType() == RecordType.EVENT
                            && r.getIntent() == ProcessIntent.FULLY_DELETED))
        .extracting(Record::getKey)
        .containsExactly(distributionKey);
  }
}
