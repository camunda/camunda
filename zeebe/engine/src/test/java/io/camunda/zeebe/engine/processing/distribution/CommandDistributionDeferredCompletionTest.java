/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.distribution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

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
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Runs distributions whose receiving partitions defer their completion against the real
 * distribution state and event appliers, driving the distribution processors on the distributing
 * partition 1: acknowledge, finish, and complete.
 */
@ExtendWith(ProcessingStateExtension.class)
final class CommandDistributionDeferredCompletionTest {

  private static final int PARTITION_COUNT = 3;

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
    partition = new Partition(state);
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
   * The distributing partition 1: its processors write to one result. FINISH is processed when the
   * test says so, as it is appended to the end of the log.
   */
  private final class Partition {
    private final FakeProcessingResultBuilder<UnifiedRecordValue> resultBuilder =
        new FakeProcessingResultBuilder<>();
    private final CommandDistributionBehavior behavior;
    private final CommandDistributionAcknowledgeProcessor acknowledgeProcessor;
    private final CommandDistributionFinishProcessor finishProcessor;
    private final CommandDistributionCompletePartitionProcessor completeProcessor;
    private int processedRecords;

    private Partition(final MutableProcessingState state) {
      final var writers =
          new Writers(() -> resultBuilder, new EventAppliers().registerEventAppliers(state));
      writers.setKeyValidator(keyGenerator);
      behavior =
          new CommandDistributionBehavior(
              state.getDistributionState(),
              writers,
              1,
              RoutingInfo.forStaticPartitions(PARTITION_COUNT),
              commandSender,
              mock(DistributionMetrics.class),
              mock(ControllableStreamClock.class));
      acknowledgeProcessor =
          new CommandDistributionAcknowledgeProcessor(
              behavior, state.getDistributionState(), writers);
      finishProcessor = new CommandDistributionFinishProcessor(behavior);
      completeProcessor =
          new CommandDistributionCompletePartitionProcessor(behavior, keyGenerator, writers, 1);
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
