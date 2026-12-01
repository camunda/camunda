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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.el.ExpressionLanguageMetrics;
import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.metrics.DistributionMetrics;
import io.camunda.zeebe.engine.processing.distribution.CommandDistributionBehavior.DistributionRequestBuilder;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.AtomicKeyGenerator;
import io.camunda.zeebe.engine.state.DefaultZeebeDbFactory;
import io.camunda.zeebe.engine.state.ProcessingDbState;
import io.camunda.zeebe.engine.state.appliers.EventAppliers;
import io.camunda.zeebe.engine.state.message.TransientPendingMessageStartProcessInstanceAskState;
import io.camunda.zeebe.engine.state.message.TransientPendingSubscriptionState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.engine.util.MockTypedRecord;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.engine.util.stream.FakeProcessingResultBuilder;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DeploymentRecord;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook.Trigger;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.processdefinition.ProcessDefinitionSuspensionRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.DeploymentIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessDefinitionSuspensionIntent;
import io.camunda.zeebe.stream.api.InterPartitionCommandSender;
import io.camunda.zeebe.stream.api.StreamClock.ControllableStreamClock;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import io.camunda.zeebe.stream.impl.state.DbKeyGenerator;
import java.nio.file.Path;
import java.time.InstantSource;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Runs distributions with hooks against the real distribution state and event appliers, driving the
 * behavior the way the distribution processors do: distribute, acknowledge each partition, and
 * finish.
 */
@ExtendWith(ProcessingStateExtension.class)
final class CommandDistributionHookTest {

  private static final int PARTITION_COUNT = 3;

  /* Injected from {@link ProcessingStateExtension} */
  private MutableProcessingState state;

  private final KeyGenerator keyGenerator = new AtomicKeyGenerator(1);
  private final ProcessDefinitionSuspensionRecord hookValue =
      new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(1L);
  private final ProcessDefinitionSuspensionRecord completedHookValue =
      new ProcessDefinitionSuspensionRecord().setProcessDefinitionKey(2L);
  private final MockTypedRecord<DeploymentRecord> command =
      new MockTypedRecord<>(
          keyGenerator.nextKey(),
          new RecordMetadata().valueType(ValueType.DEPLOYMENT).intent(DeploymentIntent.CREATE),
          new DeploymentRecord());

  private final InterPartitionCommandSender commandSender = mock(InterPartitionCommandSender.class);
  private FakeProcessingResultBuilder<UnifiedRecordValue> resultBuilder;
  private CommandDistributionBehavior behavior;

  @BeforeEach
  void setUp() {
    resultBuilder = new FakeProcessingResultBuilder<>();
    behavior = createBehavior(state, resultBuilder);
  }

  @Test
  void shouldStartDistributionWithoutHooksAsVersionOne() {
    // given
    final var key = keyGenerator.nextKey();

    // when
    behavior.withKey(key).unordered().distribute(command);

    // then
    final var started = resultBuilder.getFollowupRecords().getFirst();
    assertThat(started)
        .extracting(Record::getIntent, Record::getRecordVersion)
        .containsExactly(CommandDistributionIntent.STARTED, 1);
    assertThat(((CommandDistributionRecord) started.getValue()).getHooks()).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(Trigger.class)
  void shouldStartDistributionWithHookAsVersionTwo(final Trigger trigger) {
    // given
    final var key = keyGenerator.nextKey();
    final var request = behavior.withKey(key).unordered();

    // when
    addHook(request, trigger, hookValue).distribute(command);

    // then
    final var started = resultBuilder.getFollowupRecords().getFirst();
    assertThat(started)
        .extracting(Record::getIntent, Record::getRecordVersion)
        .containsExactly(CommandDistributionIntent.STARTED, 2);
    assertThat(((CommandDistributionRecord) started.getValue()).getHooks())
        .singleElement()
        .satisfies(hook -> assertThat(hook.getTrigger()).isEqualTo(trigger));
    assertThat(state.getDistributionState().getHook(key, trigger))
        .hasValueSatisfying(
            hook -> {
              assertThat(hook.getValueType()).isEqualTo(ValueType.PROCESS_DEFINITION_SUSPENSION);
              assertThat(hook.getIntent()).isEqualTo(ProcessDefinitionSuspensionIntent.SUSPEND);
              assertThat(hook.getCommandValue()).isEqualTo(hookValue);
            });
  }

  @ParameterizedTest
  @EnumSource(Trigger.class)
  void shouldRejectSecondHookForTheSameTrigger(final Trigger trigger) {
    // given
    final var request = behavior.withKey(keyGenerator.nextKey()).unordered();
    addHook(request, trigger, hookValue);

    // when
    final ThrowingCallable addSecondHook = () -> addHook(request, trigger, completedHookValue);

    // then
    assertThatThrownBy(addSecondHook).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldTriggerHooksImmediatelyWhenNoOtherPartitionReceivesTheCommand() {
    // given
    final var onePartitionBehavior = createBehavior(state, resultBuilder, 1);
    final var key = keyGenerator.nextKey();

    // when
    onePartitionBehavior
        .withKey(key)
        .unordered()
        .onAllCompleted(ProcessDefinitionSuspensionIntent.SUSPEND, completedHookValue)
        .onAllAcknowledged(ProcessDefinitionSuspensionIntent.SUSPEND, hookValue)
        .distribute(command);
    resultBuilder.appendRecord(
        key,
        new DeploymentRecord(),
        new RecordMetadata().recordType(RecordType.EVENT).intent(DeploymentIntent.CREATED));

    // then the hook commands come in trigger order, before the caller's later records
    assertThat(resultBuilder.getFollowupRecords())
        .extracting(Record::getKey, Record::getRecordType, Record::getIntent, Record::getValue)
        .containsExactly(
            tuple(key, RecordType.COMMAND, ProcessDefinitionSuspensionIntent.SUSPEND, hookValue),
            tuple(
                key,
                RecordType.COMMAND,
                ProcessDefinitionSuspensionIntent.SUSPEND,
                completedHookValue),
            tuple(key, RecordType.EVENT, DeploymentIntent.CREATED, new DeploymentRecord()));
    resultBuilder.flushPostCommitTasks();
    verifyNoInteractions(commandSender);
  }

  @Test
  void shouldTriggerHooksOnceAfterTheLastAcknowledgement() {
    // given
    final var key = keyGenerator.nextKey();
    behavior
        .withKey(key)
        .unordered()
        .onAllAcknowledged(ProcessDefinitionSuspensionIntent.SUSPEND, hookValue)
        .onAllCompleted(ProcessDefinitionSuspensionIntent.SUSPEND, completedHookValue)
        .distribute(command);

    // when
    acknowledgeAndFinish(behavior, resultBuilder, key);

    // then
    assertHooksTriggeredOnce(resultBuilder.getFollowupRecords(), key);
    assertThat(state.getDistributionState().getHook(key, Trigger.ALL_ACKNOWLEDGED)).isEmpty();
    assertThat(state.getDistributionState().getHook(key, Trigger.ALL_COMPLETED)).isEmpty();
  }

  @Test
  void shouldTriggerHooksOnceAfterTheLastAcknowledgementInQueue() {
    // given
    final var key = keyGenerator.nextKey();
    behavior
        .withKey(key)
        .inQueue("hook-queue")
        .onAllAcknowledged(ProcessDefinitionSuspensionIntent.SUSPEND, hookValue)
        .onAllCompleted(ProcessDefinitionSuspensionIntent.SUSPEND, completedHookValue)
        .distribute(command);

    // when
    acknowledgeAndFinish(behavior, resultBuilder, key);

    // then
    assertHooksTriggeredOnce(resultBuilder.getFollowupRecords(), key);
  }

  @Test
  void shouldTriggerHooksOnceAfterReplayingThePendingDistribution(@TempDir final Path replayDir)
      throws Exception {
    // given a pending distribution with a hook
    final var key = keyGenerator.nextKey();
    behavior
        .withKey(key)
        .unordered()
        .onAllAcknowledged(ProcessDefinitionSuspensionIntent.SUSPEND, hookValue)
        .onAllCompleted(ProcessDefinitionSuspensionIntent.SUSPEND, completedHookValue)
        .distribute(command);

    try (final var replayDb = DefaultZeebeDbFactory.defaultFactory().createDb(replayDir.toFile())) {
      final var replayedState = createState(replayDb);
      final var eventAppliers = new EventAppliers().registerEventAppliers(replayedState);

      // when replaying its events on a new state, and finishing the distribution there
      resultBuilder.getFollowupRecords().stream()
          .filter(record -> record.getRecordType() == RecordType.EVENT)
          .forEach(
              event ->
                  eventAppliers.applyState(
                      event.getKey(),
                      event.getIntent(),
                      event.getValue(),
                      event.getRecordVersion()));

      final var replayedResultBuilder = new FakeProcessingResultBuilder<UnifiedRecordValue>();
      final var replayedBehavior = createBehavior(replayedState, replayedResultBuilder);
      acknowledgeAndFinish(replayedBehavior, replayedResultBuilder, key);

      // then
      assertHooksTriggeredOnce(replayedResultBuilder.getFollowupRecords(), key);
    }
  }

  private void acknowledgeAndFinish(
      final CommandDistributionBehavior behavior,
      final FakeProcessingResultBuilder<UnifiedRecordValue> resultBuilder,
      final long key) {
    for (int partition = 2; partition <= PARTITION_COUNT; partition++) {
      assertThat(hookCommands(resultBuilder.getFollowupRecords())).isEmpty();
      behavior.onAcknowledgeDistribution(
          key,
          new CommandDistributionRecord()
              .setPartitionId(partition)
              .setValueType(ValueType.DEPLOYMENT)
              .setIntent(DeploymentIntent.CREATE));
    }

    final var finish =
        resultBuilder.getFollowupRecords().stream()
            .filter(record -> record.getIntent() == CommandDistributionIntent.FINISH)
            .findFirst()
            .orElseThrow();
    assertThat(hookCommands(resultBuilder.getFollowupRecords())).isEmpty();
    behavior.onFinish(key, (CommandDistributionRecord) finish.getValue());
  }

  private void assertHooksTriggeredOnce(
      final List<Record<UnifiedRecordValue>> records, final long key) {
    assertThat(records)
        .extracting(Record::getKey, Record::getRecordType, Record::getIntent)
        .endsWith(
            tuple(key, RecordType.EVENT, CommandDistributionIntent.FINISHED),
            tuple(key, RecordType.COMMAND, ProcessDefinitionSuspensionIntent.SUSPEND),
            tuple(key, RecordType.EVENT, CommandDistributionIntent.COMPLETED),
            tuple(key, RecordType.COMMAND, ProcessDefinitionSuspensionIntent.SUSPEND));
    assertThat(hookCommands(records))
        .extracting(Record::getValue)
        .containsExactly(hookValue, completedHookValue);
  }

  private List<Record<UnifiedRecordValue>> hookCommands(
      final List<Record<UnifiedRecordValue>> records) {
    return records.stream()
        .filter(record -> record.getIntent() == ProcessDefinitionSuspensionIntent.SUSPEND)
        .toList();
  }

  private DistributionRequestBuilder addHook(
      final DistributionRequestBuilder request,
      final Trigger trigger,
      final ProcessDefinitionSuspensionRecord value) {
    return switch (trigger) {
      case ALL_ACKNOWLEDGED ->
          request.onAllAcknowledged(ProcessDefinitionSuspensionIntent.SUSPEND, value);
      case ALL_COMPLETED ->
          request.onAllCompleted(ProcessDefinitionSuspensionIntent.SUSPEND, value);
    };
  }

  private CommandDistributionBehavior createBehavior(
      final MutableProcessingState state,
      final FakeProcessingResultBuilder<UnifiedRecordValue> resultBuilder) {
    return createBehavior(state, resultBuilder, PARTITION_COUNT);
  }

  private CommandDistributionBehavior createBehavior(
      final MutableProcessingState state,
      final FakeProcessingResultBuilder<UnifiedRecordValue> resultBuilder,
      final int partitionCount) {
    final var writers =
        new Writers(() -> resultBuilder, new EventAppliers().registerEventAppliers(state));
    writers.setKeyValidator(keyGenerator);
    return new CommandDistributionBehavior(
        state.getDistributionState(),
        writers,
        1,
        RoutingInfo.forStaticPartitions(partitionCount),
        commandSender,
        mock(DistributionMetrics.class),
        mock(ControllableStreamClock.class));
  }

  private static MutableProcessingState createState(final ZeebeDb<ZbColumnFamilies> db) {
    final var transactionContext = db.createContext();
    return new ProcessingDbState(
        Protocol.DEPLOYMENT_PARTITION,
        db,
        transactionContext,
        new DbKeyGenerator(Protocol.DEPLOYMENT_PARTITION, db, transactionContext),
        new TransientPendingSubscriptionState(),
        new TransientPendingSubscriptionState(),
        new TransientPendingMessageStartProcessInstanceAskState(),
        new EngineConfiguration(),
        InstantSource.system(),
        ExpressionLanguageMetrics.noop());
  }
}
