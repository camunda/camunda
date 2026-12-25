/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.processdefinition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.StartEventBuilder;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.ConditionalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.MessageStartEventSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.SignalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.TimerIntent;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionOutcome;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionResolvedVersionValue;
import io.camunda.zeebe.protocol.record.value.deployment.Process;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordStream;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.UnaryOperator;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

/**
 * The deployment partition suspends and resumes the versions, then distributes the command so that
 * every partition reaches the same state. The engine tests use JUnit 4 because {@link EngineRule}
 * has no JUnit 5 counterpart.
 */
public class ProcessDefinitionSuspensionMultiPartitionTest {

  private static final int PARTITION_COUNT = 3;
  private static final int OTHER_PARTITION = 2;

  @Rule public final EngineRule engine = EngineRule.multiplePartition(PARTITION_COUNT);
  @Rule public final TestWatcher recordingExporterTestWatcher = new RecordingExporterTestWatcher();

  @Test
  public void shouldSuspendOnAllPartitions() {
    // given
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());

    // when
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .suspend();

    // then
    assertDistributionFinished(suspended);
    for (int partitionId = 2; partitionId <= PARTITION_COUNT; partitionId++) {
      assertThat(
              RecordingExporter.records()
                  .withPartitionId(partitionId)
                  .between(
                      r -> r.getIntent() == ProcessDefinitionSuspensionIntent.SUSPEND,
                      r -> r.getIntent() == ProcessDefinitionSuspensionIntent.SUSPENDED))
          .extracting(Record::getIntent, Record::getRecordType)
          .containsExactly(
              tuple(ProcessDefinitionSuspensionIntent.SUSPEND, RecordType.COMMAND),
              tuple(ProcessIntent.SUSPENDED, RecordType.EVENT),
              tuple(ProcessDefinitionSuspensionIntent.SUSPENDED, RecordType.EVENT));
      assertThat(
              RecordingExporter.processRecords(ProcessIntent.SUSPENDED)
                  .withPartitionId(partitionId)
                  .getFirst()
                  .getValue())
          .extracting(Process::getProcessDefinitionKey)
          .isEqualTo(processDefinitionKey);
    }
  }

  @Test
  public void shouldResumeOnAllPartitions() {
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
            .resume();

    // then
    assertDistributionFinished(resumed);
    for (int partitionId = 2; partitionId <= PARTITION_COUNT; partitionId++) {
      assertThat(
              RecordingExporter.processRecords(ProcessIntent.RESUMED)
                  .withPartitionId(partitionId)
                  .getFirst()
                  .getValue())
          .extracting(Process::getProcessDefinitionKey)
          .isEqualTo(processDefinitionKey);
    }
  }

  @Test
  public void shouldOnlySuspendTheVersionsTheDeploymentPartitionSuspended() {
    // given - two versions, the first one already suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long firstVersionKey = deploy(processId);
    final long secondVersionKey = deploy(processId, "v2");
    assertDistributionFinished(
        engine.processDefinitionSuspension().withProcessDefinitionKey(firstVersionKey).suspend());

    // when
    final var suspended =
        engine.processDefinitionSuspension().withBpmnProcessId(processId).suspend();

    // then - the other partitions only suspend the second version, with the same outcomes
    assertDistributionFinished(suspended);
    for (int partitionId = 2; partitionId <= PARTITION_COUNT; partitionId++) {
      assertThat(
              RecordingExporter.processRecords(ProcessIntent.SUSPENDED)
                  .withPartitionId(partitionId)
                  .limit(2))
          .extracting(r -> r.getValue().getProcessDefinitionKey())
          .containsExactly(firstVersionKey, secondVersionKey);
      assertThat(requestEventOnPartition(suspended, partitionId).getValue().getResolvedVersions())
          .extracting(
              ProcessDefinitionSuspensionResolvedVersionValue::getProcessDefinitionKey,
              ProcessDefinitionSuspensionResolvedVersionValue::getOutcome)
          .containsExactly(
              tuple(firstVersionKey, ProcessDefinitionSuspensionOutcome.ALREADY_SUSPENDED),
              tuple(secondVersionKey, ProcessDefinitionSuspensionOutcome.SUSPENDED));
    }
  }

  @Test
  public void shouldNotDistributeWhenNoVersionChanges() {
    // given
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());
    assertDistributionFinished(
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .suspend());

    // when - suspended again, and resumed to have a record to wait for
    final var suspendedAgain =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .suspend();
    final var resumed =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .resume();
    assertDistributionFinished(resumed);

    // then
    assertThat(
            RecordingExporter.commandDistributionRecords(CommandDistributionIntent.STARTED)
                .withDistributionValueType(ValueType.PROCESS_DEFINITION_SUSPENSION)
                .limit(r -> r.getKey() == resumed.getKey()))
        .extracting(Record::getKey)
        .doesNotContain(suspendedAgain.getKey())
        .hasSize(2);
  }

  @Test
  public void shouldApplySuspendAndResumeInOrderWhenTheSuspensionIsSentAgain() {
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
    final var resumed =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .resume();

    // when
    final var applied =
        resendUntilAppliedOnOtherPartition(List.of(suspended.getKey(), resumed.getKey()));

    // then - the resume waited for the suspension it came after
    assertThat(applied)
        .extracting(Record::getKey, Record::getIntent)
        .containsExactly(
            tuple(suspended.getKey(), ProcessDefinitionSuspensionIntent.SUSPENDED),
            tuple(resumed.getKey(), ProcessDefinitionSuspensionIntent.RESUMED));
    assertThat(
            RecordingExporter.processRecords()
                .onlyEvents()
                .withPartitionId(OTHER_PARTITION)
                .withProcessDefinitionKey(processDefinitionKey)
                .filter(
                    r ->
                        r.getIntent() == ProcessIntent.SUSPENDED
                            || r.getIntent() == ProcessIntent.RESUMED)
                .limit(2))
        .extracting(Record::getIntent)
        .containsExactly(ProcessIntent.SUSPENDED, ProcessIntent.RESUMED);
  }

  @Test
  public void shouldSuspendOnOtherPartitionAfterRestart() {
    // given - the suspension doesn't reach the other partition before the restart
    final long processDefinitionKey = deploy(Strings.newRandomValidBpmnId());
    engine.interceptInterPartitionCommands(
        (receiver, valueType, intent, key, command) ->
            receiver != OTHER_PARTITION || valueType != ValueType.PROCESS_DEFINITION_SUSPENSION);
    final var suspended =
        engine
            .processDefinitionSuspension()
            .withProcessDefinitionKey(processDefinitionKey)
            .suspend();
    RecordingExporter.commandDistributionRecords(CommandDistributionIntent.DISTRIBUTING)
        .withPartitionId(1)
        .withRecordKey(suspended.getKey())
        .filter(r -> r.getValue().getPartitionId() == OTHER_PARTITION)
        .await();

    // when - the restart also stops dropping the command
    engine.stop();
    engine.start();

    // then
    assertThat(resendUntilAppliedOnOtherPartition(List.of(suspended.getKey())))
        .extracting(Record::getIntent)
        .containsExactly(ProcessDefinitionSuspensionIntent.SUSPENDED);
    assertThat(
            RecordingExporter.processRecords(ProcessIntent.SUSPENDED)
                .withPartitionId(OTHER_PARTITION)
                .withProcessDefinitionKey(processDefinitionKey)
                .exists())
        .isTrue();
  }

  @Test
  public void shouldCreateTimerOnDeploymentPartitionOnlyWhenSuspendingOwner() {
    // given - v2 owns the timer start event
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deployWithStartEvent(processId, "v1", s -> s.timerWithCycle("R/PT1M"));
    final long v2Key = deployWithStartEvent(processId, "v2", s -> s.timerWithCycle("R/PT1M"));

    // when
    final var suspended =
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).suspend();

    // then - the timer of v1 exists once, on the deployment partition only
    assertDistributionFinished(suspended);
    assertTimersOnDeploymentPartitionOnly(
        suspended, v1Key, TimerIntent.CREATED, TimerIntent.CANCELED, TimerIntent.CREATED);
    assertTimersOnDeploymentPartitionOnly(
        suspended, v2Key, TimerIntent.CREATED, TimerIntent.CANCELED);
  }

  @Test
  public void shouldCreateTimerOnDeploymentPartitionOnlyWhenResumingVersionNewerThanOwner() {
    // given - v1 owns the timer start event because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deployWithStartEvent(processId, "v1", s -> s.timerWithCycle("R/PT1M"));
    final long v2Key = deployWithStartEvent(processId, "v2", s -> s.timerWithCycle("R/PT1M"));
    assertDistributionFinished(
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).suspend());

    // when
    final var resumed =
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).resume();

    // then - the timer of v2 exists once again, on the deployment partition only
    assertDistributionFinished(resumed);
    assertTimersOnDeploymentPartitionOnly(
        resumed,
        v1Key,
        TimerIntent.CREATED,
        TimerIntent.CANCELED,
        TimerIntent.CREATED,
        TimerIntent.CANCELED);
    assertTimersOnDeploymentPartitionOnly(
        resumed, v2Key, TimerIntent.CREATED, TimerIntent.CANCELED, TimerIntent.CREATED);
  }

  @Test
  public void shouldHandOverMessageStartEventOnAllPartitionsWhenSuspendingOwner() {
    // given - v2 owns the message start event
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deployWithStartEvent(processId, "v1", s -> s.message(processId + "-msg"));
    final long v2Key = deployWithStartEvent(processId, "v2", s -> s.message(processId + "-msg"));

    // when
    final var suspended =
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).suspend();

    // then - v1 holds the subscription on every partition, v2 lost it everywhere
    assertDistributionFinished(suspended);
    assertMessageSubscriptionsOnAllPartitions(
        suspended,
        v1Key,
        MessageStartEventSubscriptionIntent.CREATED,
        MessageStartEventSubscriptionIntent.DELETED,
        MessageStartEventSubscriptionIntent.CREATED);
    assertMessageSubscriptionsOnAllPartitions(
        suspended,
        v2Key,
        MessageStartEventSubscriptionIntent.CREATED,
        MessageStartEventSubscriptionIntent.DELETED);
  }

  @Test
  public void shouldHandOverSignalStartEventOnAllPartitionsWhenSuspendingOwner() {
    // given - v2 owns the signal start event
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deployWithStartEvent(processId, "v1", s -> s.signal(processId + "-sig"));
    final long v2Key = deployWithStartEvent(processId, "v2", s -> s.signal(processId + "-sig"));

    // when
    final var suspended =
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).suspend();

    // then - v1 holds the subscription on every partition, v2 lost it everywhere
    assertDistributionFinished(suspended);
    assertSignalSubscriptionsOnAllPartitions(
        suspended,
        v1Key,
        SignalSubscriptionIntent.CREATED,
        SignalSubscriptionIntent.DELETED,
        SignalSubscriptionIntent.CREATED);
    assertSignalSubscriptionsOnAllPartitions(
        suspended, v2Key, SignalSubscriptionIntent.CREATED, SignalSubscriptionIntent.DELETED);
  }

  @Test
  public void shouldHandOverMessageStartEventOnAllPartitionsWhenResumingVersionNewerThanOwner() {
    // given - v1 owns the message start event because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deployWithStartEvent(processId, "v1", s -> s.message(processId + "-msg"));
    final long v2Key = deployWithStartEvent(processId, "v2", s -> s.message(processId + "-msg"));
    assertDistributionFinished(
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).suspend());

    // when
    final var resumed =
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).resume();

    // then - v2 holds the subscription on every partition again, v1 lost it everywhere
    assertDistributionFinished(resumed);
    assertMessageSubscriptionsOnAllPartitions(
        resumed,
        v1Key,
        MessageStartEventSubscriptionIntent.CREATED,
        MessageStartEventSubscriptionIntent.DELETED,
        MessageStartEventSubscriptionIntent.CREATED,
        MessageStartEventSubscriptionIntent.DELETED);
    assertMessageSubscriptionsOnAllPartitions(
        resumed,
        v2Key,
        MessageStartEventSubscriptionIntent.CREATED,
        MessageStartEventSubscriptionIntent.DELETED,
        MessageStartEventSubscriptionIntent.CREATED);
  }

  @Test
  public void shouldHandOverSignalStartEventOnAllPartitionsWhenResumingVersionNewerThanOwner() {
    // given - v1 owns the signal start event because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deployWithStartEvent(processId, "v1", s -> s.signal(processId + "-sig"));
    final long v2Key = deployWithStartEvent(processId, "v2", s -> s.signal(processId + "-sig"));
    assertDistributionFinished(
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).suspend());

    // when
    final var resumed =
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).resume();

    // then - v2 holds the subscription on every partition again, v1 lost it everywhere
    assertDistributionFinished(resumed);
    assertSignalSubscriptionsOnAllPartitions(
        resumed,
        v1Key,
        SignalSubscriptionIntent.CREATED,
        SignalSubscriptionIntent.DELETED,
        SignalSubscriptionIntent.CREATED,
        SignalSubscriptionIntent.DELETED);
    assertSignalSubscriptionsOnAllPartitions(
        resumed,
        v2Key,
        SignalSubscriptionIntent.CREATED,
        SignalSubscriptionIntent.DELETED,
        SignalSubscriptionIntent.CREATED);
  }

  @Test
  public void shouldHandOverConditionalStartEventOnAllPartitionsWhenSuspendingOwner() {
    // given - v2 owns the conditional start event
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key =
        deployWithStartEvent(processId, "v1", s -> s.condition(c -> c.condition("=x > 0")));
    final long v2Key =
        deployWithStartEvent(processId, "v2", s -> s.condition(c -> c.condition("=x > 0")));

    // when
    final var suspended =
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).suspend();

    // then - v1 holds the subscription on every partition, v2 lost it everywhere
    assertDistributionFinished(suspended);
    assertConditionalSubscriptionsOnAllPartitions(
        suspended,
        v1Key,
        ConditionalSubscriptionIntent.CREATED,
        ConditionalSubscriptionIntent.DELETED,
        ConditionalSubscriptionIntent.CREATED);
    assertConditionalSubscriptionsOnAllPartitions(
        suspended,
        v2Key,
        ConditionalSubscriptionIntent.CREATED,
        ConditionalSubscriptionIntent.DELETED);
  }

  @Test
  public void
      shouldHandOverConditionalStartEventOnAllPartitionsWhenResumingVersionNewerThanOwner() {
    // given - v1 owns the conditional start event because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key =
        deployWithStartEvent(processId, "v1", s -> s.condition(c -> c.condition("=x > 0")));
    final long v2Key =
        deployWithStartEvent(processId, "v2", s -> s.condition(c -> c.condition("=x > 0")));
    assertDistributionFinished(
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).suspend());

    // when
    final var resumed =
        engine.processDefinitionSuspension().withProcessDefinitionKey(v2Key).resume();

    // then - v2 holds the subscription on every partition again, v1 lost it everywhere
    assertDistributionFinished(resumed);
    assertConditionalSubscriptionsOnAllPartitions(
        resumed,
        v1Key,
        ConditionalSubscriptionIntent.CREATED,
        ConditionalSubscriptionIntent.DELETED,
        ConditionalSubscriptionIntent.CREATED,
        ConditionalSubscriptionIntent.DELETED);
    assertConditionalSubscriptionsOnAllPartitions(
        resumed,
        v2Key,
        ConditionalSubscriptionIntent.CREATED,
        ConditionalSubscriptionIntent.DELETED,
        ConditionalSubscriptionIntent.CREATED);
  }

  @Test
  public void shouldNotTouchOwnerStartEventsOnAnyPartitionWhenSuspendingAndResumingNonOwner() {
    // given - v2 owns the timer start event of one process and the message start event of another
    final var timerProcessId = Strings.newRandomValidBpmnId();
    final var messageProcessId = Strings.newRandomValidBpmnId();
    final long timerV1Key =
        deployWithStartEvent(timerProcessId, "v1", s -> s.timerWithCycle("R/PT1M"));
    final long timerV2Key =
        deployWithStartEvent(timerProcessId, "v2", s -> s.timerWithCycle("R/PT1M"));
    final long messageV1Key =
        deployWithStartEvent(messageProcessId, "v1", s -> s.message(messageProcessId + "-msg"));
    final long messageV2Key =
        deployWithStartEvent(messageProcessId, "v2", s -> s.message(messageProcessId + "-msg"));

    // when - the older versions are suspended and resumed again
    for (final long olderVersionKey : new long[] {timerV1Key, messageV1Key}) {
      assertDistributionFinished(
          engine.processDefinitionSuspension().withProcessDefinitionKey(olderVersionKey).suspend());
    }
    final var resumedTimer =
        engine.processDefinitionSuspension().withProcessDefinitionKey(timerV1Key).resume();
    final var resumedMessage =
        engine.processDefinitionSuspension().withProcessDefinitionKey(messageV1Key).resume();
    assertDistributionFinished(resumedTimer);
    assertDistributionFinished(resumedMessage);

    // then - the owner keeps its timer and subscriptions: nothing is cancelled, and nothing is
    // created again, which would restart a timer cycle. The older versions are not touched either.
    assertTimersOnDeploymentPartitionOnly(resumedTimer, timerV2Key, TimerIntent.CREATED);
    assertTimersOnDeploymentPartitionOnly(
        resumedTimer, timerV1Key, TimerIntent.CREATED, TimerIntent.CANCELED);
    assertMessageSubscriptionsOnAllPartitions(
        resumedMessage, messageV2Key, MessageStartEventSubscriptionIntent.CREATED);
    assertMessageSubscriptionsOnAllPartitions(
        resumedMessage,
        messageV1Key,
        MessageStartEventSubscriptionIntent.CREATED,
        MessageStartEventSubscriptionIntent.DELETED);
  }

  private long deploy(final String processId) {
    return deploy(processId, "task");
  }

  /**
   * Deploys a version with a start event that is configured by the given function, and waits until
   * every partition has it. A different task ID makes a new version of the same process.
   */
  private long deployWithStartEvent(
      final String processId, final String taskId, final UnaryOperator<StartEventBuilder> start) {
    final BpmnModelInstance process =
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

  /**
   * The records a partition wrote while it applied the given command: everything up to the next
   * command after its request event. Partitions export independently, so there is no point in
   * another partition's log that is known to follow all of them.
   */
  private static RecordStream recordsOfPartition(
      final Record<ProcessDefinitionSuspensionRecordValue> requestEvent, final int partitionId) {
    final var ownRequestEvent = requestEventOnPartition(requestEvent, partitionId);
    return RecordingExporter.records()
        .withPartitionId(partitionId)
        .limit(
            r ->
                r.getPosition() > ownRequestEvent.getPosition()
                    && r.getRecordType() == RecordType.COMMAND);
  }

  private static void assertTimersOnDeploymentPartitionOnly(
      final Record<ProcessDefinitionSuspensionRecordValue> requestEvent,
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
                          recordsOfPartition(requestEvent, partition)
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

  private static void assertMessageSubscriptionsOnAllPartitions(
      final Record<ProcessDefinitionSuspensionRecordValue> requestEvent,
      final long processDefinitionKey,
      final Intent... intents) {
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      final int partition = partitionId;
      RecordingExporter.await()
          .untilAsserted(
              () ->
                  assertThat(
                          recordsOfPartition(requestEvent, partition)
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

  private static void assertSignalSubscriptionsOnAllPartitions(
      final Record<ProcessDefinitionSuspensionRecordValue> requestEvent,
      final long processDefinitionKey,
      final Intent... intents) {
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      final int partition = partitionId;
      RecordingExporter.await()
          .untilAsserted(
              () ->
                  assertThat(
                          recordsOfPartition(requestEvent, partition)
                              .signalSubscriptionRecords()
                              .onlyEvents()
                              .withProcessDefinitionKey(processDefinitionKey)
                              .withPartitionId(partition)
                              .toList())
                      .describedAs(
                          "signal subscriptions of %d on partition %d",
                          processDefinitionKey, partition)
                      .extracting(Record::getIntent)
                      .containsExactly(intents));
    }
  }

  private static void assertConditionalSubscriptionsOnAllPartitions(
      final Record<ProcessDefinitionSuspensionRecordValue> requestEvent,
      final long processDefinitionKey,
      final Intent... intents) {
    for (int partitionId = 1; partitionId <= PARTITION_COUNT; partitionId++) {
      final int partition = partitionId;
      RecordingExporter.await()
          .untilAsserted(
              () ->
                  assertThat(
                          recordsOfPartition(requestEvent, partition)
                              .conditionalSubscriptionRecords()
                              .onlyEvents()
                              .withProcessDefinitionKey(processDefinitionKey)
                              .withPartitionId(partition)
                              .toList())
                      .describedAs(
                          "conditional subscriptions of %d on partition %d",
                          processDefinitionKey, partition)
                      .extracting(Record::getIntent)
                      .containsExactly(intents));
    }
  }

  /** A different element ID makes a new version of the same process. */
  private long deploy(final String processId, final String elementId) {
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess(processId).startEvent().task(elementId).endEvent().done();
    return engine
        .deployment()
        .withXmlResource(process)
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  /** The request event another partition wrote when it applied the distributed command. */
  private static Record<ProcessDefinitionSuspensionRecordValue> requestEventOnPartition(
      final Record<ProcessDefinitionSuspensionRecordValue> requestEvent, final int partitionId) {
    return RecordingExporter.processDefinitionSuspensionRecords()
        .onlyEvents()
        .withPartitionId(partitionId)
        .withRecordKey(requestEvent.getKey())
        .getFirst();
  }

  private static void assertDistributionFinished(final Record<?> requestEvent) {
    assertThat(
            RecordingExporter.commandDistributionRecords(CommandDistributionIntent.FINISHED)
                .withPartitionId(1)
                .withRecordKey(requestEvent.getKey())
                .exists())
        .describedAs("the distribution of %s finished", requestEvent.getIntent())
        .isTrue();
  }

  /**
   * Moves time forward until the other partition has applied the distributed commands with the
   * given keys, so that a lost command is sent again. Returns the request events of the other
   * partition, in the order it applied them.
   */
  private List<Record<ProcessDefinitionSuspensionRecordValue>> resendUntilAppliedOnOtherPartition(
      final List<Long> keys) {
    RecordingExporter.await()
        .untilAsserted(
            () -> {
              engine
                  .getClock()
                  .addTime(EngineConfiguration.DEFAULT_COMMAND_REDISTRIBUTION_INTERVAL);
              assertThat(appliedOnOtherPartition(keys)).hasSameSizeAs(keys);
            });
    return appliedOnOtherPartition(keys);
  }

  private static List<Record<ProcessDefinitionSuspensionRecordValue>> appliedOnOtherPartition(
      final List<Long> keys) {
    return RecordingExporter.processDefinitionSuspensionRecords()
        .onlyEvents()
        .withPartitionId(OTHER_PARTITION)
        .filter(event -> keys.contains(event.getKey()))
        .limit(keys.size())
        .toList();
  }
}
