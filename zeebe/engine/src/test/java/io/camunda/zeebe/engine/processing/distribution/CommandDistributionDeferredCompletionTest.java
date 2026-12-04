/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.distribution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.metrics.DistributionMetrics;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.AtomicKeyGenerator;
import io.camunda.zeebe.engine.state.appliers.EventAppliers;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.engine.util.MockTypedRecord;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.engine.util.stream.FakeProcessingResultBuilder;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DeploymentRecord;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.stream.api.InterPartitionCommandSender;
import io.camunda.zeebe.stream.api.StreamClock.ControllableStreamClock;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

/**
 * Runs distributions whose receiving partitions defer their completion against the real
 * distribution state and event appliers. It drives the distribution processors on the distributing
 * partition 1 (acknowledge, finish, and complete) and the deferral API on the receiving partitions.
 */
@ExtendWith(ProcessingStateExtension.class)
final class CommandDistributionDeferredCompletionTest {

  private static final int PARTITION_COUNT = 3;
  private static final long REFERENCE_KEY = 123L;

  /* Injected from {@link ProcessingStateExtension} */
  private MutableProcessingState state;

  private final KeyGenerator keyGenerator = new AtomicKeyGenerator(1);
  private final ProcessDefinitionSuspensionRecord completedHookValue =
      new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(2L);
  private final InterPartitionCommandSender commandSender = mock(InterPartitionCommandSender.class);
  private long completeKeys;
  private Partition partition;

  @BeforeEach
  void setUp() {
    partition = new Partition(state, 1, PARTITION_COUNT);
  }

  @ParameterizedTest
  @MethodSource("deferringPartitions")
  void shouldCompleteOnceEveryDeferringPartitionCompleted(final Set<Integer> deferringPartitions) {
    // given
    final var key = partition.distributeWithOnAllCompletedHook();

    // when
    for (int receiver = 2; receiver <= PARTITION_COUNT; receiver++) {
      partition.acknowledge(key, receiver, deferringPartitions.contains(receiver));
    }
    partition.processFinish();

    // then
    assertThat(partition.records()).anyMatch(isEvent(key, CommandDistributionIntent.FINISHED));
    deferringPartitions.forEach(
        receiver -> {
          assertThat(partition.records())
              .noneMatch(isEvent(key, CommandDistributionIntent.COMPLETED));
          partition.complete(key, receiver);
        });
    assertCompletedOnce(partition.records(), key);
    assertThat(state.getDistributionState().hasPendingCompletion(key)).isFalse();
  }

  @Test
  void shouldCompleteOnceWhenCompletedBeforeFinish() {
    // given the last acknowledgement wrote FINISH, which is not yet processed
    final var key = partition.distributeWithOnAllCompletedHook();
    partition.acknowledge(key, 2, true);
    partition.acknowledge(key, 3, false);

    // when
    partition.complete(key, 2);
    partition.processFinish();

    // then
    assertThat(partition.records())
        .filteredOn(record -> record.getKey() == key)
        .extracting(Record::getRecordType, Record::getIntent)
        .containsSubsequence(
            tuple(RecordType.EVENT, CommandDistributionIntent.PARTITION_COMPLETED),
            tuple(RecordType.EVENT, CommandDistributionIntent.FINISHED),
            tuple(RecordType.EVENT, CommandDistributionIntent.COMPLETED));
    assertCompletedOnce(partition.records(), key);
  }

  @Test
  void shouldAcknowledgeAsDeferredWhenCompletedBeforeAcknowledged() {
    // given
    final var key = partition.distributeWithOnAllCompletedHook();
    partition.acknowledge(key, 3, false);

    // when
    partition.complete(key, 2);
    partition.processFinish();
    partition.acknowledge(key, 2, true);

    // then
    assertThat(partition.records())
        .filteredOn(record -> record.getKey() == key)
        .extracting(Record::getRecordType, Record::getIntent)
        .containsSubsequence(
            tuple(RecordType.EVENT, CommandDistributionIntent.ACKNOWLEDGED),
            tuple(RecordType.EVENT, CommandDistributionIntent.PARTITION_COMPLETED),
            tuple(RecordType.EVENT, CommandDistributionIntent.FINISHED),
            tuple(RecordType.EVENT, CommandDistributionIntent.COMPLETED),
            tuple(RecordType.COMMAND_REJECTION, CommandDistributionIntent.ACKNOWLEDGE));
    assertThat(partition.records())
        .filteredOn(isEvent(key, CommandDistributionIntent.ACKNOWLEDGED))
        .extracting(record -> (CommandDistributionRecord) record.getValue())
        .filteredOn(ack -> ack.getPartitionId() == 2)
        .extracting(CommandDistributionRecord::isCompletionDeferred)
        .containsExactly(true);
    assertCompletedOnce(partition.records(), key);
    assertThat(state.getDistributionState().hasPendingCompletion(key)).isFalse();
  }

  @Test
  void shouldCompleteOnLastAcknowledgementWhenDeferringPartitionCompletedBefore() {
    // given partition 2 deferred and completed while partition 3 has not acknowledged yet
    final var key = partition.distributeWithOnAllCompletedHook();
    partition.acknowledge(key, 2, true);
    partition.complete(key, 2);
    partition.processFinish();
    assertThat(partition.records())
        .noneMatch(isEvent(key, CommandDistributionIntent.FINISHED))
        .noneMatch(isEvent(key, CommandDistributionIntent.COMPLETED));

    // when
    partition.acknowledge(key, 3, false);
    partition.processFinish();

    // then
    assertThat(partition.records()).anyMatch(isEvent(key, CommandDistributionIntent.FINISHED));
    assertCompletedOnce(partition.records(), key);
    assertThat(state.getDistributionState().hasPendingCompletion(key)).isFalse();
  }

  @Test
  void shouldCompleteOnlyOnceTheScalingPartitionIsBootstrappedAndCompleted() {
    // given partition 3 is scaling up when the distribution starts
    state.getRoutingState().initializeRoutingInfo(2);
    state.getRoutingState().setDesiredPartitions(Set.of(1, 2, 3), 1L);
    final var redistributionScheduler =
        new CommandRedistributionScheduler(
            partition.behavior, partition.routingInfo, new EngineConfiguration());
    final var key = partition.distributeWithOnAllCompletedHook();
    partition.acknowledge(key, 2, false);
    partition.processFinish();
    partition.resultBuilder.flushPostCommitTasks();
    redistributionScheduler.runRetryCycle();
    redistributionScheduler.runRetryCycle();
    verify(commandSender, never())
        .sendCommand(
            eq(3), eq(ValueType.DEPLOYMENT), eq(DeploymentIntent.CREATE), eq(key), any(), any());
    assertThat(partition.records())
        .noneMatch(isEvent(key, CommandDistributionIntent.FINISHED))
        .noneMatch(isEvent(key, CommandDistributionIntent.COMPLETED));

    // when partition 3 is bootstrapped, gets the command, and acknowledges it as deferred
    state.getRoutingState().activatePartition(3);
    redistributionScheduler.runRetryCycle();
    redistributionScheduler.runRetryCycle();
    verify(commandSender)
        .sendCommand(
            eq(3), eq(ValueType.DEPLOYMENT), eq(DeploymentIntent.CREATE), eq(key), any(), any());
    partition.acknowledge(key, 3, true);
    partition.processFinish();

    // then
    assertThat(partition.records())
        .anyMatch(isEvent(key, CommandDistributionIntent.FINISHED))
        .noneMatch(isEvent(key, CommandDistributionIntent.COMPLETED));
    partition.complete(key, 3);
    assertCompletedOnce(partition.records(), key);
  }

  @Test
  void shouldRejectButAcknowledgeDuplicateComplete() {
    // given
    final var key = partition.distributeWithOnAllCompletedHook();
    partition.acknowledge(key, 2, true);
    partition.acknowledge(key, 3, false);
    partition.processFinish();
    partition.complete(key, 2);
    final var recordCount = partition.records().size();

    // when
    final var completeKey = partition.complete(key, 2);

    // then
    assertThat(partition.records().subList(recordCount, partition.records().size()))
        .extracting(Record::getRecordType, Record::getRejectionType)
        .containsExactly(tuple(RecordType.COMMAND_REJECTION, RejectionType.NOT_FOUND));
    partition.resultBuilder.flushPostCommitTasks();
    verify(commandSender)
        .sendCommand(
            eq(2),
            eq(ValueType.COMMAND_DISTRIBUTION),
            eq(CommandDistributionIntent.ACKNOWLEDGE),
            eq(completeKey),
            any());
  }

  @Test
  void shouldDoNothingWhenCompletingWithoutDeferral() {
    // given
    final var receiver = new Partition(state, 2, PARTITION_COUNT);

    // when
    receiver.completeSuspension();

    // then
    assertThat(receiver.records()).isEmpty();
  }

  @Test
  void shouldRejectDeferringANewCommand() {
    // given
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var newCommand =
        new MockTypedRecord<>(
            Protocol.encodePartitionId(2, 1),
            new RecordMetadata()
                .recordType(RecordType.COMMAND)
                .valueType(ValueType.PROCESS_DEFINITION_SUSPENSION)
                .intent(ProcessDefinitionSuspensionIntent.SUSPEND),
            new ProcessDefinitionSuspensionRecord());

    // when
    final ThrowingCallable deferNewCommand =
        () -> receiver.behavior.deferCompletion(newCommand, REFERENCE_KEY);

    // then
    assertThatThrownBy(deferNewCommand).isInstanceOf(IllegalStateException.class);
    assertThat(receiver.records()).isEmpty();
  }

  @Test
  void shouldDeferCompletionOnce() {
    // given
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var key = keyGenerator.nextKey();
    receiver.deferCompletion(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);

    // when
    receiver.deferCompletion(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);

    // then
    assertThat(receiver.records())
        .extracting(Record::getIntent)
        .containsExactly(CommandDistributionIntent.COMPLETION_DEFERRED);
  }

  @Test
  void shouldRejectDeferringOtherWorkForTheSameDistribution() {
    // given
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var key = keyGenerator.nextKey();
    receiver.deferCompletion(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);

    // when
    final ThrowingCallable deferOtherWork =
        () ->
            receiver.deferCompletion(
                key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY + 1);

    // then
    assertThatThrownBy(deferOtherWork).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldAcknowledgeAsDeferredUntilCompleted() {
    // given partition 2 deferred completing a distributed command and acknowledged it
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var key = keyGenerator.nextKey();
    receiver.deferCompletion(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);
    receiver.behavior.acknowledgeCommand(
        suspensionCommand(key, ProcessDefinitionSuspensionIntent.SUSPEND));

    // when the retried command is acknowledged again, before and after completing the work
    receiver.behavior.acknowledgeCommand(
        suspensionCommand(key, ProcessDefinitionSuspensionIntent.SUSPEND));
    receiver.completeSuspension();
    receiver.behavior.acknowledgeCommand(
        suspensionCommand(key, ProcessDefinitionSuspensionIntent.SUSPEND));

    // then
    receiver.resultBuilder.flushPostCommitTasks();
    final var acknowledgements = ArgumentCaptor.forClass(UnifiedRecordValue.class);
    verify(commandSender, times(3))
        .sendCommand(
            eq(1),
            eq(ValueType.COMMAND_DISTRIBUTION),
            eq(CommandDistributionIntent.ACKNOWLEDGE),
            eq(key),
            acknowledgements.capture());
    assertThat(acknowledgements.getAllValues())
        .extracting(ack -> ((CommandDistributionRecord) ack).isCompletionDeferred())
        .containsExactly(true, true, false);
  }

  @Test
  void shouldCompleteEveryDistributionDeferredForTheSameWork() {
    // given
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var firstSuspend = keyGenerator.nextKey();
    final var secondSuspend = keyGenerator.nextKey();
    final var resume = keyGenerator.nextKey();
    final var otherEntitySuspend = keyGenerator.nextKey();
    receiver.deferCompletion(
        firstSuspend, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);
    receiver.deferCompletion(
        secondSuspend, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);
    receiver.deferCompletion(resume, ProcessDefinitionSuspensionIntent.RESUME, REFERENCE_KEY);
    receiver.deferCompletion(
        otherEntitySuspend, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY + 1);

    // when
    receiver.completeSuspension();

    // then
    assertThat(receiver.records())
        .filteredOn(record -> record.getIntent() == CommandDistributionIntent.COMPLETE_PARTITION)
        .extracting(record -> ((CommandDistributionRecord) record.getValue()).getDistributionKey())
        .containsExactlyInAnyOrder(firstSuspend, secondSuspend);
    final var distributionState = state.getDistributionState();
    assertThat(distributionState.hasDeferral(firstSuspend)).isFalse();
    assertThat(distributionState.hasDeferral(secondSuspend)).isFalse();
    assertThat(distributionState.hasDeferral(resume)).isTrue();
    assertThat(distributionState.hasDeferral(otherEntitySuspend)).isTrue();
  }

  @SuppressWarnings("unchecked")
  private static TypedRecord<ProcessDefinitionSuspensionRecord> suspensionCommand(
      final long key, final ProcessDefinitionSuspensionIntent intent) {
    final TypedRecord<ProcessDefinitionSuspensionRecord> command = mock(TypedRecord.class);
    when(command.getKey()).thenReturn(key);
    when(command.getValueType()).thenReturn(ValueType.PROCESS_DEFINITION_SUSPENSION);
    when(command.getIntent()).thenReturn(intent);
    when(command.isCommandDistributed()).thenReturn(true);
    return command;
  }

  private static Stream<Set<Integer>> deferringPartitions() {
    return Stream.of(Set.of(), Set.of(2), Set.of(2, 3));
  }

  private void assertCompletedOnce(final List<Record<UnifiedRecordValue>> records, final long key) {
    assertThat(records)
        .filteredOn(record -> record.getKey() == key)
        .extracting(Record::getRecordType, Record::getIntent)
        .containsSubsequence(
            tuple(RecordType.EVENT, CommandDistributionIntent.COMPLETED),
            tuple(RecordType.COMMAND, ProcessDefinitionSuspensionIntent.SUSPEND));
    assertThat(records)
        .filteredOn(record -> record.getIntent() == ProcessDefinitionSuspensionIntent.SUSPEND)
        .extracting(Record::getValue)
        .containsExactly(completedHookValue);
    assertThat(records).filteredOn(isEvent(key, CommandDistributionIntent.COMPLETED)).hasSize(1);
  }

  private static Predicate<Record<UnifiedRecordValue>> isEvent(
      final long key, final Intent intent) {
    return record ->
        record.getKey() == key
            && record.getRecordType() == RecordType.EVENT
            && record.getIntent() == intent;
  }

  /**
   * A partition, by default the distributing partition 1: its processors write to one result.
   * FINISH is processed when the test says so, as it is appended to the end of the log.
   */
  private final class Partition {
    private final FakeProcessingResultBuilder<UnifiedRecordValue> resultBuilder =
        new FakeProcessingResultBuilder<>();
    private final RoutingInfo routingInfo;
    private final CommandDistributionBehavior behavior;
    private final CommandDistributionAcknowledgeProcessor acknowledgeProcessor;
    private final CommandDistributionFinishProcessor finishProcessor;
    private final CommandDistributionCompletePartitionProcessor completeProcessor;
    private int processedRecords;

    private Partition(
        final MutableProcessingState state, final int partitionId, final int partitionCount) {
      final var writers =
          new Writers(() -> resultBuilder, new EventAppliers().registerEventAppliers(state));
      writers.setKeyValidator(keyGenerator);
      routingInfo =
          RoutingInfo.dynamic(
              state.getRoutingState(), RoutingInfo.forStaticPartitions(partitionCount));
      behavior =
          new CommandDistributionBehavior(
              state.getDistributionState(),
              writers,
              partitionId,
              routingInfo,
              commandSender,
              mock(DistributionMetrics.class),
              mock(ControllableStreamClock.class));
      acknowledgeProcessor =
          new CommandDistributionAcknowledgeProcessor(
              behavior, state.getDistributionState(), writers);
      finishProcessor = new CommandDistributionFinishProcessor(behavior);
      completeProcessor =
          new CommandDistributionCompletePartitionProcessor(
              behavior, keyGenerator, writers, partitionId);
    }

    private List<Record<UnifiedRecordValue>> records() {
      return resultBuilder.getFollowupRecords();
    }

    private long distributeWithOnAllCompletedHook() {
      final var key = keyGenerator.nextKey();
      behavior
          .withKey(key)
          .unordered()
          .onAllCompleted(ProcessDefinitionSuspensionIntent.SUSPEND, completedHookValue)
          .distribute(
              new MockTypedRecord<>(
                  keyGenerator.nextKey(),
                  new RecordMetadata()
                      .valueType(ValueType.DEPLOYMENT)
                      .intent(DeploymentIntent.CREATE),
                  new DeploymentRecord()));
      processedRecords = records().size();
      return key;
    }

    private void acknowledge(final long key, final int receiver, final boolean deferred) {
      final var acknowledgeRecord =
          new CommandDistributionRecord()
              .setPartitionId(receiver)
              .setValueType(ValueType.DEPLOYMENT)
              .setIntent(DeploymentIntent.CREATE)
              .setCompletionDeferred(deferred);
      acknowledgeProcessor.processRecord(
          command(key, CommandDistributionIntent.ACKNOWLEDGE, acknowledgeRecord));
    }

    /**
     * @return the key of the COMPLETE_PARTITION, distributed by the receiver
     */
    private long complete(final long key, final int receiver) {
      final var completeKey = Protocol.encodePartitionId(receiver, ++completeKeys);
      final var completeRecord =
          new CommandDistributionRecord()
              .setPartitionId(receiver)
              .setValueType(ValueType.DEPLOYMENT)
              .setIntent(DeploymentIntent.CREATE)
              .setDistributionKey(key);
      completeProcessor.processDistributedCommand(
          command(completeKey, CommandDistributionIntent.COMPLETE_PARTITION, completeRecord));
      return completeKey;
    }

    private void completeSuspension() {
      behavior.completeCommand(
          ValueType.PROCESS_DEFINITION_SUSPENSION,
          ProcessDefinitionSuspensionIntent.SUSPEND,
          REFERENCE_KEY);
    }

    private void deferCompletion(
        final long key, final ProcessDefinitionSuspensionIntent intent, final long referenceKey) {
      behavior.deferCompletion(suspensionCommand(key, intent), referenceKey);
    }

    private void processFinish() {
      final var newRecords = List.copyOf(records().subList(processedRecords, records().size()));
      newRecords.stream()
          .filter(record -> record.getIntent() == CommandDistributionIntent.FINISH)
          .forEach(
              finish ->
                  finishProcessor.processRecord(
                      command(
                          finish.getKey(),
                          CommandDistributionIntent.FINISH,
                          (CommandDistributionRecord) finish.getValue())));
      processedRecords = records().size();
    }

    private MockTypedRecord<CommandDistributionRecord> command(
        final long key, final Intent intent, final CommandDistributionRecord value) {
      return new MockTypedRecord<>(
          key,
          new RecordMetadata()
              .recordType(RecordType.COMMAND)
              .valueType(ValueType.COMMAND_DISTRIBUTION)
              .intent(intent),
          value);
    }
  }
}
