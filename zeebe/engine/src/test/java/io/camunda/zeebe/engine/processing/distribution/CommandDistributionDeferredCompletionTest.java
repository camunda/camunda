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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.metrics.DistributionMetrics;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior.DistributionRequestBuilder;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.AtomicKeyGenerator;
import io.camunda.zeebe.engine.state.appliers.EventAppliers;
import io.camunda.zeebe.engine.state.distribution.DistributionReference;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.engine.util.MockTypedRecord;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.engine.util.stream.FakeProcessingResultBuilder;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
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
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

/**
 * Runs distributions whose partitions defer their completion against the real distribution state
 * and event appliers. It drives the distribution processors on the distributing partition 1
 * (acknowledge, finish, and complete) and the deferral API on the distributing and receiving
 * partitions.
 */
@ExtendWith(ProcessingStateExtension.class)
final class CommandDistributionDeferredCompletionTest {

  private static final int PARTITION_COUNT = 3;
  private static final long REFERENCE_KEY = 123L;
  private static final String QUEUE = "queue";
  private static final DistributionReference DEPLOYMENT_REFERENCE =
      DistributionReference.of(ValueType.DEPLOYMENT, DeploymentIntent.CREATE, REFERENCE_KEY);

  /* Injected from {@link ProcessingStateExtension} */
  private MutableProcessingState state;

  private final KeyGenerator keyGenerator = new AtomicKeyGenerator(1);
  private final ProcessDefinitionSuspensionRecord acknowledgedHookValue =
      new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(1L);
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
    partition.processCommands();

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
    partition.processCommands();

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
    partition.processCommands();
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
    partition.processCommands();
    assertThat(partition.records())
        .noneMatch(isEvent(key, CommandDistributionIntent.FINISHED))
        .noneMatch(isEvent(key, CommandDistributionIntent.COMPLETED));

    // when
    partition.acknowledge(key, 3, false);
    partition.processCommands();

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
    partition.processCommands();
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

  @ParameterizedTest
  @ValueSource(ints = {1, PARTITION_COUNT})
  void shouldCompleteOnlyAfterOwnCompletionWhenDeferringOwnCompletion(final int partitionCount) {
    // given
    final var source = new Partition(state, 1, partitionCount);
    final var key = source.distributeDeferringOwnCompletion();
    for (int receiver = 2; receiver <= partitionCount; receiver++) {
      source.acknowledge(key, receiver, false);
    }
    source.processCommands();
    assertThat(source.records()).noneMatch(isEvent(key, CommandDistributionIntent.COMPLETED));

    // when
    source.completeOwn();
    source.processCommands();

    // then
    assertThat(source.records())
        .filteredOn(record -> record.getKey() == key)
        .extracting(Record::getRecordType, Record::getIntent)
        .containsSubsequence(
            tuple(RecordType.EVENT, CommandDistributionIntent.STARTED),
            tuple(RecordType.EVENT, CommandDistributionIntent.COMPLETION_DEFERRED),
            tuple(RecordType.EVENT, CommandDistributionIntent.FINISHED),
            tuple(RecordType.COMMAND, ProcessDefinitionSuspensionIntent.RESUME),
            tuple(RecordType.EVENT, CommandDistributionIntent.DEFERRAL_COMPLETED),
            tuple(RecordType.EVENT, CommandDistributionIntent.PARTITION_COMPLETED),
            tuple(RecordType.EVENT, CommandDistributionIntent.COMPLETED),
            tuple(RecordType.COMMAND, ProcessDefinitionSuspensionIntent.SUSPEND));
    assertThat(source.records())
        .filteredOn(isEvent(key, CommandDistributionIntent.PARTITION_COMPLETED))
        .extracting(record -> ((CommandDistributionRecord) record.getValue()).getPartitionId())
        .containsExactly(1);
    assertCompletedOnce(source.records(), key);
    assertThat(state.getDistributionState().hasPendingCompletion(key)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(ints = {1, PARTITION_COUNT})
  void shouldCompleteOnceFinishedWhenOwnCompletionReportedRightAfterDistributing(
      final int partitionCount) {
    // given
    final var source = new Partition(state, 1, partitionCount);
    final var key = source.distributeDeferringOwnCompletion();
    source.completeOwn();
    source.processCommands();

    // when
    for (int receiver = 2; receiver <= partitionCount; receiver++) {
      source.acknowledge(key, receiver, false);
    }
    source.processCommands();

    // then
    assertThat(source.records())
        .filteredOn(record -> record.getKey() == key)
        .extracting(Record::getRecordType, Record::getIntent)
        .containsSubsequence(
            tuple(RecordType.EVENT, CommandDistributionIntent.STARTED),
            tuple(RecordType.EVENT, CommandDistributionIntent.COMPLETION_DEFERRED),
            tuple(RecordType.EVENT, CommandDistributionIntent.DEFERRAL_COMPLETED),
            tuple(RecordType.EVENT, CommandDistributionIntent.PARTITION_COMPLETED),
            tuple(RecordType.EVENT, CommandDistributionIntent.COMPLETED))
        .containsSubsequence(
            tuple(RecordType.EVENT, CommandDistributionIntent.FINISHED),
            tuple(RecordType.EVENT, CommandDistributionIntent.COMPLETED));
    assertCompletedOnce(source.records(), key);
  }

  @Test
  void shouldWriteNothingWhenCompletingOwnShareAgain() {
    // given
    partition.distributeDeferringOwnCompletion();
    partition.completeOwn();
    partition.processCommands();
    final var recordCount = partition.records().size();

    // when
    partition.completeOwn();

    // then
    assertThat(partition.records()).hasSize(recordCount);
  }

  @Test
  void shouldCompleteOwnShareOnceWhenCompletedTwiceInTheSameProcessingStep() {
    // given
    final var key = partition.distributeDeferringOwnCompletion();

    // when
    partition.completeOwn();
    partition.completeOwn();

    // then
    assertThat(partition.records())
        .filteredOn(record -> record.getKey() == key)
        .extracting(Record::getIntent)
        .filteredOn(
            intent ->
                intent == CommandDistributionIntent.DEFERRAL_COMPLETED
                    || intent == CommandDistributionIntent.PARTITION_COMPLETED)
        .containsExactly(
            CommandDistributionIntent.DEFERRAL_COMPLETED,
            CommandDistributionIntent.PARTITION_COMPLETED);
    assertThat(partition.records())
        .noneMatch(record -> record.getIntent() == CommandDistributionIntent.COMPLETE_PARTITION);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldCompleteOnlyAfterOwnAndReceiverCompletion(final boolean ownCompletesFirst) {
    // given partition 1 deferred its own completion and partition 2 acknowledged as deferred
    final var key = partition.distributeDeferringOwnCompletion();
    partition.acknowledge(key, 2, true);
    partition.acknowledge(key, 3, false);
    partition.processCommands();

    // when both complete, in either order
    if (ownCompletesFirst) {
      partition.completeOwn();
      partition.processCommands();
      assertThat(partition.records()).noneMatch(isEvent(key, CommandDistributionIntent.COMPLETED));
      partition.complete(key, 2);
    } else {
      partition.complete(key, 2);
      assertThat(partition.records()).noneMatch(isEvent(key, CommandDistributionIntent.COMPLETED));
      partition.completeOwn();
      partition.processCommands();
    }

    // then
    assertCompletedOnce(partition.records(), key);
    assertThat(partition.records())
        .filteredOn(isEvent(key, CommandDistributionIntent.PARTITION_COMPLETED))
        .extracting(record -> ((CommandDistributionRecord) record.getValue()).getPartitionId())
        .containsExactlyInAnyOrder(1, 2);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, PARTITION_COUNT})
  void shouldCompleteEveryOwnDistributionDeferredForTheSameWork(final int partitionCount) {
    // given two distributions of partition 1 wait on the same own work, e.g. a re-delete
    final var source = new Partition(state, 1, partitionCount);
    final var first = source.distributeDeferringOwnCompletion();
    final var second = source.distributeDeferringOwnCompletion();
    for (int receiver = 2; receiver <= partitionCount; receiver++) {
      source.acknowledge(first, receiver, false);
      source.acknowledge(second, receiver, false);
    }
    source.processCommands();

    // when
    source.completeOwn();
    source.processCommands();

    // then
    assertThat(source.records())
        .filteredOn(isEvent(first, CommandDistributionIntent.COMPLETED))
        .hasSize(1);
    assertThat(source.records())
        .filteredOn(isEvent(second, CommandDistributionIntent.COMPLETED))
        .hasSize(1);
  }

  @Test
  void shouldReleaseQueueContinuationBeforeOwnCompletionWhenDeferringOwnCompletionInQueue() {
    // given an ordered distribution deferring its own completion, and a continuation after it
    final var key = partition.distribute(QUEUE, request -> request.deferCompletion(REFERENCE_KEY));
    final var continuationKey = keyGenerator.nextKey();
    partition
        .behavior
        .withKey(continuationKey)
        .afterQueue(QUEUE)
        .continueWith(
            ValueType.PROCESS_DEFINITION_SUSPENSION,
            ProcessDefinitionSuspensionIntent.RESUME,
            acknowledgedHookValue,
            AuthInfo.EMPTY);

    // when all receivers acknowledge, and the own work completes afterwards
    partition.acknowledge(key, 2, false);
    partition.acknowledge(key, 3, false);
    partition.processCommands();
    partition.completeOwn();
    partition.processCommands();

    // then the continuation is released on FINISHED, before the distribution completes
    assertThat(partition.records())
        .extracting(Record::getKey, Record::getRecordType, Record::getIntent)
        .containsSubsequence(
            tuple(key, RecordType.EVENT, CommandDistributionIntent.FINISHED),
            tuple(continuationKey, RecordType.COMMAND, ProcessDefinitionSuspensionIntent.RESUME),
            tuple(key, RecordType.EVENT, CommandDistributionIntent.DEFERRAL_COMPLETED),
            tuple(key, RecordType.EVENT, CommandDistributionIntent.COMPLETED));
    assertCompletedOnce(partition.records(), key);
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
        () -> receiver.behavior.acknowledgeCommand(newCommand, Deferral.of(REFERENCE_KEY));

    // then
    assertThatThrownBy(deferNewCommand).isInstanceOf(IllegalStateException.class);
    assertThat(receiver.records()).isEmpty();
  }

  @Test
  void shouldDeferCompletionOnce() {
    // given
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var key = keyGenerator.nextKey();
    receiver.acknowledgeDeferred(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);

    // when
    receiver.acknowledgeDeferred(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);

    // then
    assertThat(receiver.records())
        .extracting(Record::getIntent)
        .containsExactly(CommandDistributionIntent.COMPLETION_DEFERRED);
  }

  @Test
  void shouldKeepTheExistingDeferralAndStillAcknowledgeWhenDeferringOtherWork() {
    // given
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var key = keyGenerator.nextKey();
    receiver.acknowledgeDeferred(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);

    // when
    receiver.acknowledgeDeferred(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY + 1);

    // then both commands are acknowledged as deferred, so the sender stops retrying
    receiver.resultBuilder.flushPostCommitTasks();
    final var acknowledgements = ArgumentCaptor.forClass(UnifiedRecordValue.class);
    verify(commandSender, times(2))
        .sendCommand(
            eq(1),
            eq(ValueType.COMMAND_DISTRIBUTION),
            eq(CommandDistributionIntent.ACKNOWLEDGE),
            eq(key),
            acknowledgements.capture());
    assertThat(acknowledgements.getAllValues())
        .extracting(ack -> ((CommandDistributionRecord) ack).isCompletionDeferred())
        .containsExactly(true, true);
    assertThat(receiver.records())
        .extracting(Record::getIntent)
        .containsExactly(CommandDistributionIntent.COMPLETION_DEFERRED);

    // and completing the ignored work does nothing
    receiver.behavior.completeDeferral(
        ValueType.PROCESS_DEFINITION_SUSPENSION,
        ProcessDefinitionSuspensionIntent.SUSPEND,
        REFERENCE_KEY + 1);
    assertThat(receiver.records())
        .extracting(Record::getIntent)
        .containsExactly(CommandDistributionIntent.COMPLETION_DEFERRED);

    // and the distribution completes with the existing deferral's work
    receiver.completeSuspension();
    assertThat(receiver.records())
        .filteredOn(record -> record.getIntent() == CommandDistributionIntent.COMPLETE_PARTITION)
        .extracting(record -> ((CommandDistributionRecord) record.getValue()).getDistributionKey())
        .containsExactly(key);
  }

  @Test
  void shouldFindDistributionByReferenceUntilCompleted() {
    // given a distribution with a reference, deferred by this partition and partition 2
    final var key = partition.distribute(request -> request.deferCompletion(REFERENCE_KEY));
    partition.acknowledge(key, 2, true);
    partition.acknowledge(key, 3, false);
    partition.processCommands();
    assertThat(partition.records()).anyMatch(isEvent(key, CommandDistributionIntent.FINISHED));
    final var foundWhileDeferred =
        partition.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE);

    // when every partition completed, this one first
    partition.completeOwn();
    partition.processCommands();
    final var foundAfterOwnCompletion =
        partition.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE);
    partition.complete(key, 2);

    // then
    assertThat(foundWhileDeferred).contains(key);
    assertThat(foundAfterOwnCompletion).contains(key);
    assertCompletedOnce(partition.records(), key);
    assertThat(partition.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE)).isEmpty();
  }

  @Test
  void shouldNotTrackDistributionWithoutReference() {
    // when
    partition.distributeWithOnAllCompletedHook();

    // then
    assertThat(partition.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE)).isEmpty();
  }

  @Test
  void shouldRejectASecondReference() {
    // given
    final var request = partition.behavior.withKey(keyGenerator.nextKey()).unordered();
    request.deferCompletion(REFERENCE_KEY);

    // when
    final ThrowingCallable secondReference = () -> request.deferCompletion(REFERENCE_KEY);

    // then
    assertThatThrownBy(secondReference).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldCompleteInOnePartitionClusterWhenOwnShareCompletedInTheSameProcessingStep() {
    // given
    final var single = new Partition(state, 1, 1);

    // when the processor defers and completes its own work in the same step
    final var key = single.distribute(request -> request.deferCompletion(REFERENCE_KEY));
    single.completeOwn();
    single.processCommands();

    // then
    assertCompletedOnce(single.records(), key);
    assertThat(single.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE)).isEmpty();
    assertThat(state.getDistributionState().getDistributionKeys(DEPLOYMENT_REFERENCE)).isEmpty();
  }

  @Test
  void shouldFindDistributionDeferringOwnCompletionInOnePartitionClusterUntilCompleted() {
    // given
    final var single = new Partition(state, 1, 1);
    final var key = single.distribute(request -> request.deferCompletion(REFERENCE_KEY));
    single.processCommands();
    final var foundBeforeCompleting =
        single.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE);

    // when
    single.completeOwn();
    single.processCommands();

    // then
    assertThat(foundBeforeCompleting).contains(key);
    assertCompletedOnce(single.records(), key);
    assertThat(single.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE)).isEmpty();
    assertThat(state.getDistributionState().getDistributionKeys(DEPLOYMENT_REFERENCE)).isEmpty();
  }

  @Test
  void shouldFindDistributionWhoseOwnShareCompletedInTheSameProcessingStepUntilCompleted() {
    // given the processor defers and completes its own work in the same step
    final var key = partition.distribute(request -> request.deferCompletion(REFERENCE_KEY));
    partition.completeOwn();
    partition.acknowledge(key, 2, true);
    partition.acknowledge(key, 3, false);
    partition.processCommands();
    final var foundWhileReceiverDefers =
        partition.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE);

    // when
    partition.complete(key, 2);

    // then
    assertThat(foundWhileReceiverDefers).contains(key);
    assertCompletedOnce(partition.records(), key);
    assertThat(partition.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE)).isEmpty();
    assertThat(state.getDistributionState().getDistributionKeys(DEPLOYMENT_REFERENCE)).isEmpty();
  }

  @Test
  void shouldNotFindADistributionThisPartitionDeferredAsReceiver() {
    // given partition 2 deferred completing a command that partition 1 distributed
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var key = keyGenerator.nextKey();
    receiver.acknowledgeDeferred(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);

    // when
    final var found =
        receiver.behavior.findDistributionByReference(
            DistributionReference.of(
                ValueType.PROCESS_DEFINITION_SUSPENSION,
                ProcessDefinitionSuspensionIntent.SUSPEND,
                REFERENCE_KEY));

    // then
    assertThat(found).isEmpty();
  }

  @Test
  void shouldFindTheOtherDistributionWithTheSameReferenceWhenOneCompleted() {
    // given two distributions with the same reference, both deferred by partition 2
    final var first = partition.distribute(request -> request.deferCompletion(REFERENCE_KEY));
    final var second = partition.distribute(request -> request.deferCompletion(REFERENCE_KEY));
    partition.completeOwn();
    for (final var key : List.of(first, second)) {
      partition.acknowledge(key, 2, true);
      partition.acknowledge(key, 3, false);
    }
    partition.processCommands();

    // when
    partition.complete(first, 2);

    // then
    assertThat(partition.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE))
        .contains(second);
  }

  @Test
  void shouldFindQueuedDistributionWhileItWaits() {
    // given a distribution ahead in the queue
    partition.distribute(QUEUE, UnaryOperator.identity());

    // when
    final var queued =
        partition.distribute(QUEUE, request -> request.deferCompletion(REFERENCE_KEY));

    // then
    assertThat(partition.records())
        .noneMatch(isEvent(queued, CommandDistributionIntent.DISTRIBUTING));
    assertThat(partition.behavior.findDistributionByReference(DEPLOYMENT_REFERENCE))
        .contains(queued);
  }

  @Test
  void shouldAcknowledgeAsDeferredUntilCompleted() {
    // given partition 2 deferred completing a distributed command and acknowledged it
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var key = keyGenerator.nextKey();
    receiver.acknowledgeDeferred(key, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);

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
  @SuppressWarnings("unchecked")
  void shouldNotCompleteWhenCompletedBeforeDeferringInTheSameStep() {
    // given a distribution that partition 2 receives
    final var key = partition.distributeWithOnAllCompletedHook();
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final TypedRecord<DeploymentRecord> distributedCommand = mock(TypedRecord.class);
    when(distributedCommand.getKey()).thenReturn(key);
    when(distributedCommand.getValueType()).thenReturn(ValueType.DEPLOYMENT);
    when(distributedCommand.getIntent()).thenReturn(DeploymentIntent.CREATE);
    when(distributedCommand.isCommandDistributed()).thenReturn(true);

    // when its work finishes in the same step, completing before deferring
    receiver.completeOwn();
    receiver.behavior.acknowledgeCommand(distributedCommand, Deferral.of(REFERENCE_KEY));
    partition.acknowledge(key, 2, true);
    partition.acknowledge(key, 3, false);
    partition.processCommands();

    // then the early completion is lost and the distribution hangs: this pins the documented
    // limitation and should flip if early completions are ever remembered
    assertThat(receiver.records())
        .noneMatch(record -> record.getIntent() == CommandDistributionIntent.COMPLETE_PARTITION);
    assertThat(partition.records()).anyMatch(isEvent(key, CommandDistributionIntent.FINISHED));
    assertThat(partition.records()).noneMatch(isEvent(key, CommandDistributionIntent.COMPLETED));
    assertThat(state.getDistributionState().hasPendingCompletion(key, 2)).isTrue();
    assertThat(state.getDistributionState().getReferenceId(key)).isPresent();
  }

  @Test
  void shouldCompleteEveryDistributionDeferredForTheSameWork() {
    // given
    final var receiver = new Partition(state, 2, PARTITION_COUNT);
    final var firstSuspend = keyGenerator.nextKey();
    final var secondSuspend = keyGenerator.nextKey();
    final var resume = keyGenerator.nextKey();
    final var otherEntitySuspend = keyGenerator.nextKey();
    receiver.acknowledgeDeferred(
        firstSuspend, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);
    receiver.acknowledgeDeferred(
        secondSuspend, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY);
    receiver.acknowledgeDeferred(resume, ProcessDefinitionSuspensionIntent.RESUME, REFERENCE_KEY);
    receiver.acknowledgeDeferred(
        otherEntitySuspend, ProcessDefinitionSuspensionIntent.SUSPEND, REFERENCE_KEY + 1);

    // when
    receiver.completeSuspension();

    // then
    assertThat(receiver.records())
        .filteredOn(record -> record.getIntent() == CommandDistributionIntent.COMPLETE_PARTITION)
        .extracting(record -> ((CommandDistributionRecord) record.getValue()).getDistributionKey())
        .containsExactlyInAnyOrder(firstSuspend, secondSuspend);
    final var distributionState = state.getDistributionState();
    assertThat(distributionState.getReferenceId(firstSuspend)).isEmpty();
    assertThat(distributionState.getReferenceId(secondSuspend)).isEmpty();
    assertThat(distributionState.getReferenceId(resume)).isPresent();
    assertThat(distributionState.getReferenceId(otherEntitySuspend)).isPresent();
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
   * A partition, by default the distributing partition 1: its processors write to one result. The
   * commands it writes, FINISH and CONTINUE, are processed in log order when the test says so, as
   * they are appended to the end of the log.
   */
  private final class Partition {
    private final FakeProcessingResultBuilder<UnifiedRecordValue> resultBuilder =
        new FakeProcessingResultBuilder<>();
    private final RoutingInfo routingInfo;
    private final CommandDistributionBehavior behavior;
    private final CommandDistributionAcknowledgeProcessor acknowledgeProcessor;
    private final CommandDistributionFinishProcessor finishProcessor;
    private final CommandDistributionCompletePartitionProcessor completeProcessor;
    private final CommandDistributionContinueProcessor continueProcessor;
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
      continueProcessor =
          new CommandDistributionContinueProcessor(state.getDistributionState(), writers);
    }

    private List<Record<UnifiedRecordValue>> records() {
      return resultBuilder.getFollowupRecords();
    }

    private long distributeWithOnAllCompletedHook() {
      return distribute(UnaryOperator.identity());
    }

    private long distributeDeferringOwnCompletion() {
      return distribute(
          request ->
              request
                  .onAllAcknowledged(
                      ProcessDefinitionSuspensionIntent.RESUME, acknowledgedHookValue)
                  .deferCompletion(REFERENCE_KEY));
    }

    private long distribute(final UnaryOperator<DistributionRequestBuilder> options) {
      return distribute(null, options);
    }

    private long distribute(
        final @Nullable String queue, final UnaryOperator<DistributionRequestBuilder> options) {
      final var key = keyGenerator.nextKey();
      final var request =
          queue == null ? behavior.withKey(key).unordered() : behavior.withKey(key).inQueue(queue);
      options
          .apply(
              request.onAllCompleted(ProcessDefinitionSuspensionIntent.SUSPEND, completedHookValue))
          .distribute(
              new MockTypedRecord<>(
                  keyGenerator.nextKey(),
                  new RecordMetadata()
                      .valueType(ValueType.DEPLOYMENT)
                      .intent(DeploymentIntent.CREATE),
                  new DeploymentRecord()));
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

    private void completeOwn() {
      behavior.completeDeferral(ValueType.DEPLOYMENT, DeploymentIntent.CREATE, REFERENCE_KEY);
    }

    private void completeSuspension() {
      behavior.completeDeferral(
          ValueType.PROCESS_DEFINITION_SUSPENSION,
          ProcessDefinitionSuspensionIntent.SUSPEND,
          REFERENCE_KEY);
    }

    private void acknowledgeDeferred(
        final long key, final ProcessDefinitionSuspensionIntent intent, final long referenceKey) {
      final var command = suspensionCommand(key, intent);
      behavior.acknowledgeCommand(command, Deferral.of(referenceKey));
    }

    private void processCommands() {
      while (processedRecords < records().size()) {
        final var record = records().get(processedRecords++);
        if (record.getRecordType() == RecordType.COMMAND
            && record.getIntent() == CommandDistributionIntent.FINISH) {
          finishProcessor.processRecord(command(record));
        } else if (record.getRecordType() == RecordType.COMMAND
            && record.getIntent() == CommandDistributionIntent.CONTINUE) {
          continueProcessor.processRecord(command(record));
        }
      }
    }

    private MockTypedRecord<CommandDistributionRecord> command(
        final Record<UnifiedRecordValue> record) {
      return command(
          record.getKey(), record.getIntent(), (CommandDistributionRecord) record.getValue());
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
