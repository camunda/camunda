/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.distribution;

import io.camunda.zeebe.engine.metrics.DistributionMetrics;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.SideEffectWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedCommandWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.distribution.DistributionQueue;
import io.camunda.zeebe.engine.state.immutable.DistributionState;
import io.camunda.zeebe.engine.state.immutable.DistributionState.PendingDistributionVisitor;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.stream.api.InterPartitionCommandSender;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamClock.ControllableStreamClock;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The network communication between the partitions is unreliable. To allow communication between
 * partitions in a reliable way, we've built command distribution: a way for partitions to send,
 * receive, and acknowledge (or retry sending) commands between partitions.
 *
 * <p>This behavior allows distributing a command to other partitions, and for those receiving
 * partitions to acknowledge the distributed commands back to the partition that started.
 *
 * @see <a
 *     href="https://github.com/camunda/camunda/blob/main/zeebe/docs/generalized_distribution.md">
 *     generalized_distribution.md</a>
 */
public final class CommandDistributionBehavior implements StreamProcessorLifecycleAware {

  private final DistributionState distributionState;
  private final TypedCommandWriter commandWriter;
  private final StateWriter stateWriter;
  private final SideEffectWriter sideEffectWriter;
  private final RoutingInfo routingInfo;
  private final InterPartitionCommandSender interPartitionCommandSender;

  private final int currentPartitionId;

  // Records are expensive to construct, so we create them once and reuse them
  private final CommandDistributionRecord commandDistributionStarted =
      new CommandDistributionRecord();
  private final CommandDistributionRecord commandDistributionDistributing =
      new CommandDistributionRecord();
  private final CommandDistributionRecord commandDistributionEnqueued =
      new CommandDistributionRecord();
  private final CommandDistributionRecord commandDistributionContinuation =
      new CommandDistributionRecord();

  private final DistributionMetrics distributionMetrics;
  private final Writers writers;
  private final ControllableStreamClock clock;

  /**
   * Handlers that run on the distributing partition once all partitions acknowledged a distributed
   * command, keyed by the distributed command. This is the hook ADR 0015 lists as the future
   * improvement {@code onAllAcknowledged}, offered per command instead of as a generic callback.
   */
  private final Map<DistributedCommand, DistributionFinishedHandler> finishedHandlers =
      new HashMap<>();

  public CommandDistributionBehavior(
      final DistributionState distributionState,
      final Writers writers,
      final int currentPartition,
      final RoutingInfo routingInfo,
      final InterPartitionCommandSender partitionCommandSender,
      final DistributionMetrics distributionMetrics,
      final ControllableStreamClock clock) {
    this.distributionState = distributionState;
    this.writers = writers;
    commandWriter = writers.command();
    stateWriter = writers.state();
    sideEffectWriter = writers.sideEffect();
    this.routingInfo = routingInfo;
    interPartitionCommandSender = partitionCommandSender;
    currentPartitionId = currentPartition;
    this.distributionMetrics = distributionMetrics;
    this.clock = clock;
  }

  public CommandDistributionBehavior withScheduledState(final DistributionState state) {
    return new CommandDistributionBehavior(
        state,
        writers,
        currentPartitionId,
        routingInfo,
        interPartitionCommandSender,
        distributionMetrics,
        clock);
  }

  @Override
  public void onRecovered(final ReadonlyStreamProcessorContext context) {
    getMetrics().reset();

    getDistributionState()
        .foreachCommandDistribution(
            (distributionKey, record) -> {
              getMetrics().addActiveDistribution();
              return true;
            });

    getDistributionState()
        .foreachPendingDistribution(
            (distributionKey, record) -> {
              getMetrics().addPendingDistribution(record.getPartitionId(), record.getQueueId());
              return true;
            });

    getDistributionState()
        .foreachRetriableDistribution(
            (distributionKey, record) -> {
              getMetrics().addInflightDistribution(record.getPartitionId(), record.getQueueId());
              return true;
            });
  }

  /**
   * Starts a new command distribution request.
   *
   * @param distributionKey the key to identify this unique command distribution. The key is used to
   *     store the pending distribution, as the key of distributed command, to identify the
   *     distributing partition when processing the distributed command, and as the key to correlate
   *     the ACKNOWLEDGE command to the pending distribution. This can be a newly generated key, or
   *     the key identifying the entity that's being distributed. Please note that it must be unique
   *     for command distribution. Don't reuse the key to distribute another command. Don't reuse
   *     the key to distribute another command until the previous command distribution has been
   *     completed. Additionally, the key determines the order in which the commands are distributed
   *     if they are distributed ordered, i.e. a queue is specified.
   */
  public RequestBuilder withKey(final long distributionKey) {
    return new DistributionRequest(distributionKey);
  }

  /**
   * Distributes a command to the specified partitions.
   *
   * @param distributionKey the key to identify this unique command distribution. The key is used to
   *     store the pending distribution, as the key of distributed command, to identify the
   *     distributing partition when processing the distributed command, and as the key to correlate
   *     the ACKNOWLEDGE command to the pending distribution. This can be a newly generated key, or
   *     the key identifying the entity that's being distributed. Please note that it must be unique
   *     for command distribution. Don't reuse the key to distribute another command. Don't reuse
   *     the key to distribute another command until the previous command distribution has been
   *     completed.
   * @param queue the queue to distribute the command to or null if the distribution can be
   *     unordered.
   * @param valueType the type of the command to distribute
   * @param intent the intent of the command to distribute
   * @param value the value of the command to distribute
   * @param authInfo Auth info that will be attached to the distributed command, for receiving
   *     partitions to check authorizations. May be null to not distribute any auth info.
   * @param partitions the partitions to distribute the command to
   */
  private <T extends UnifiedRecordValue> void distributeCommand(
      final String queue,
      final long distributionKey,
      final ValueType valueType,
      final Intent intent,
      final T value,
      final AuthInfo authInfo,
      final Set<Integer> partitions) {
    if (!reachesOtherPartitions(partitions)) {
      return;
    }

    commandDistributionStarted.reset();

    final var distributionRecord =
        commandDistributionStarted
            .setQueueId(queue)
            .setPartitionId(currentPartitionId)
            .setValueType(valueType)
            .setIntent(intent)
            .setCommandValue(value);

    if (authInfo != null) {
      distributionRecord.setAuthInfo(authInfo);
    }

    stateWriter.appendFollowUpEvent(
        distributionKey, CommandDistributionIntent.STARTED, distributionRecord);

    partitions.stream()
        .filter(partition -> partition != currentPartitionId)
        .forEach(
            partition -> distributeToPartition(partition, distributionRecord, distributionKey));

    getMetrics().startedDistribution();
    getMetrics().addActiveDistribution();
  }

  /**
   * Whether a distribution to all partitions reaches a partition other than this one. If it
   * doesn't, distributing a command does nothing, so no distribution finishes either.
   */
  public boolean distributesToOtherPartitions() {
    return reachesOtherPartitions(routingInfo.desiredPartitions());
  }

  private boolean reachesOtherPartitions(final Set<Integer> partitions) {
    return !partitions.isEmpty()
        && !(partitions.size() == 1 && partitions.contains(currentPartitionId));
  }

  private void distributeToPartition(
      final int partition,
      final CommandDistributionRecord distributionRecord,
      final long distributionKey) {
    final var distributionQueue = Optional.ofNullable(distributionRecord.getQueueId());
    distributionQueue.ifPresent(queue -> enqueueDistribution(queue, partition, distributionKey));

    getMetrics().addPendingDistribution(partition, distributionRecord.getQueueId());

    final var canDistributeImmediately =
        distributionQueue
            .flatMap(queue -> distributionState.getNextQueuedDistributionKey(queue, partition))
            .filter(nextDistributionKey -> nextDistributionKey != distributionKey)
            .isEmpty();

    // Only distribute immediately if there are no other distributions in the queue.
    // If there are, we skip distributing immediately and wait the preceding distribution to be
    // acknowledged which then triggers this distribution.
    if (canDistributeImmediately) {
      startDistributing(
          partition,
          distributionRecord,
          distributionKey,
          !routingInfo.isPartitionScaling(partition));
    }
  }

  private void enqueueDistribution(
      final String queue, final int partition, final long distributionKey) {
    commandDistributionEnqueued.reset();
    stateWriter.appendFollowUpEvent(
        distributionKey,
        CommandDistributionIntent.ENQUEUED,
        commandDistributionEnqueued.setQueueId(queue).setPartitionId(partition));
  }

  /**
   * If the given distribution was part of a queue, the next distribution from the queue is started.
   */
  private void distributeNextInQueue(final String queue, final int partition) {
    distributionState
        .getNextQueuedDistributionKey(queue, partition)
        .ifPresent(
            nextDistributionKey ->
                startDistributing(
                    partition,
                    distributionState.getCommandDistributionRecord(nextDistributionKey, partition),
                    nextDistributionKey,
                    true));
  }

  private void continueAfterQueue(final String queue) {
    if (distributionState.hasQueuedDistributions(queue)) {
      return;
    }
    distributionState.forEachContinuationCommand(
        queue, key -> handleContinuationCommand(queue, key));
  }

  private void handleContinuationCommand(final String queue, final long key) {
    commandDistributionContinuation.reset();
    commandDistributionContinuation.setQueueId(queue);
    commandDistributionContinuation.setPartitionId(currentPartitionId);
    commandWriter.appendFollowUpCommand(
        key, CommandDistributionIntent.CONTINUE, commandDistributionContinuation);
  }

  private void startDistributing(
      final int partition,
      final CommandDistributionRecord distributionRecord,
      final long distributionKey,
      final boolean executeSideEffect) {
    final var valueType = distributionRecord.getValueType();
    final var intent = distributionRecord.getIntent();
    final var queueId = distributionRecord.getQueueId();

    commandDistributionDistributing.reset();

    // We don't need the actual record in the DISTRIBUTING event applier. In order to prevent
    // reaching the max message size we don't set the record value here.
    stateWriter.appendFollowUpEvent(
        distributionKey,
        CommandDistributionIntent.DISTRIBUTING,
        commandDistributionDistributing
            .setPartitionId(partition)
            .setValueType(valueType)
            .setQueueId(queueId)
            .setIntent(intent)
            .setStartTime(clock.millis()));

    getMetrics().addInflightDistribution(partition, queueId);

    if (executeSideEffect) {
      // This getter makes a hard copy of the command value, which we need to send the command to
      // the
      // other partition in a side effect. It does not appear to be possible to reuse a single
      // instance for distributing to all partitions in the form of a method parameter, but it's not
      // fully clear why that leads to problems. We suspect that it's because the command value is a
      // mutable object, and it is somehow modified before the side effect is executed. Instead, we
      // have to copy this value for every partition.
      final var commandValue = distributionRecord.getCommandValue();
      final var authInfo = distributionRecord.getAuthInfo();

      sideEffectWriter.appendSideEffect(
          () -> {
            interPartitionCommandSender.sendCommand(
                partition, valueType, intent, distributionKey, commandValue, authInfo);
          });
    }
  }

  /**
   * Acknowledges that a command was distributed to another partition successfully.
   *
   * @param command the command that was distributed
   */
  public <T extends UnifiedRecordValue> void acknowledgeCommand(final TypedRecord<T> command) {
    final long distributionKey = command.getKey();

    // ACKNOWLEDGE must be a new record as it is transmitted as a side effect
    final var acknowledgeRecord =
        new CommandDistributionRecord()
            .setPartitionId(currentPartitionId)
            .setValueType(command.getValueType())
            .setIntent(command.getIntent());

    final int receiverPartitionId = Protocol.decodePartitionId(distributionKey);
    sideEffectWriter.appendSideEffect(
        () -> {
          interPartitionCommandSender.sendCommand(
              receiverPartitionId,
              ValueType.COMMAND_DISTRIBUTION,
              CommandDistributionIntent.ACKNOWLEDGE,
              distributionKey,
              acknowledgeRecord);
        });

    getMetrics().sentAcknowledgeDistribution(receiverPartitionId);
  }

  private <T extends UnifiedRecordValue> void requestContinuation(
      final String queue,
      final long key,
      final ValueType valueType,
      final Intent intent,
      final T value,
      final AuthInfo authInfo) {
    final var writeImmediately = !distributionState.hasQueuedDistributions(queue);

    if (writeImmediately) {
      commandWriter.appendFollowUpCommand(key, intent, value);
      return;
    }

    commandDistributionContinuation.reset();
    commandDistributionContinuation.setQueueId(queue);
    commandDistributionContinuation.setPartitionId(currentPartitionId);
    commandDistributionContinuation.setValueType(valueType);
    commandDistributionContinuation.setIntent(intent);
    commandDistributionContinuation.setCommandValue(value);
    commandDistributionContinuation.setAuthInfo(authInfo);

    stateWriter.appendFollowUpEvent(
        key, CommandDistributionIntent.CONTINUATION_REQUESTED, commandDistributionContinuation);
  }

  public DistributionMetrics getMetrics() {
    return distributionMetrics;
  }

  public DistributionState getDistributionState() {
    return distributionState;
  }

  public InterPartitionCommandSender getCommandSender() {
    return interPartitionCommandSender;
  }

  public void onAcknowledgeDistribution(
      final long distributionKey, final CommandDistributionRecord recordValue) {
    final var partitionId = recordValue.getPartitionId();
    final var queueId = distributionState.getQueueIdForDistribution(distributionKey);

    // finish the distribution for the partition that acknowledged the distribution
    stateWriter.appendFollowUpEvent(
        distributionKey, CommandDistributionIntent.ACKNOWLEDGED, recordValue);

    getMetrics().removeInflightDistribution(partitionId, queueId.orElse(null));
    getMetrics().removePendingDistribution(partitionId, queueId.orElse(null));

    // Distribute next in queue if the distribution was part of a queue
    queueId.ifPresent(queue -> distributeNextInQueue(queue, partitionId));

    // Finish the distribution if there are no more pending distributions
    if (!distributionState.hasPendingDistribution(distributionKey)) {
      final var finishRecord =
          new CommandDistributionRecord()
              .setPartitionId(currentPartitionId)
              .setValueType(recordValue.getValueType())
              .setIntent(recordValue.getIntent());
      queueId.ifPresent(finishRecord::setQueueId);

      commandWriter.appendFollowUpCommand(
          distributionKey, CommandDistributionIntent.FINISH, finishRecord);
    }
  }

  /**
   * Registers a handler that runs on the distributing partition when the distribution of the given
   * command finished, i.e. every partition acknowledged it.
   *
   * @throws IllegalStateException if a handler is already registered for the command
   */
  public void onDistributionFinished(
      final ValueType valueType, final Intent intent, final DistributionFinishedHandler handler) {
    final var key = new DistributedCommand(valueType, intent);
    if (finishedHandlers.putIfAbsent(key, handler) != null) {
      throw new IllegalStateException(
          "A distribution finished handler is already registered for %s %s"
              .formatted(valueType, intent));
    }
  }

  public void onFinish(
      final long distributionKey, final CommandDistributionRecord distributionRecord) {

    // Must run before FINISHED is written: its applier deletes the stored command.
    final var handler =
        finishedHandlers.get(
            new DistributedCommand(
                distributionRecord.getValueType(), distributionRecord.getIntent()));
    if (handler != null) {
      handler.onDistributionFinished(
          distributionKey,
          distributionState.getCommandDistributionRecord(distributionKey, currentPartitionId));
    }

    Optional.ofNullable(distributionRecord.getQueueId()).ifPresent(this::continueAfterQueue);

    stateWriter.appendFollowUpEvent(
        distributionKey, CommandDistributionIntent.FINISHED, distributionRecord);

    getMetrics().removeActiveDistribution();
  }

  public void onScheduledRetry(
      final long distributionKey, final CommandDistributionRecord distributionRecord) {

    getMetrics()
        .retryInflightDistribution(
            distributionRecord.getPartitionId(), distributionRecord.getQueueId());

    getCommandSender()
        .sendCommand(
            distributionRecord.getPartitionId(),
            distributionRecord.getValueType(),
            distributionRecord.getIntent(),
            distributionKey,
            distributionRecord.getCommandValue(),
            distributionRecord.getAuthInfo());
  }

  public void foreachRetriableDistribution(final PendingDistributionVisitor consumer) {
    distributionState.foreachRetriableDistribution(consumer);
  }

  private record DistributedCommand(ValueType valueType, Intent intent) {}

  public interface RequestBuilder {
    DistributionRequestBuilder unordered();

    DistributionRequestBuilder inQueue(String queue);

    default DistributionRequestBuilder inQueue(final DistributionQueue queue) {
      return inQueue(queue.getQueueId());
    }

    ContinuationRequestBuilder afterQueue(String queue);

    default ContinuationRequestBuilder afterQueue(final DistributionQueue queue) {
      return afterQueue(queue.getQueueId());
    }
  }

  public interface DistributionRequestBuilder {
    /** Specifies the single partition that this command will be distributed to. */
    DistributionRequestBuilder forPartition(int partition);

    /** Specifies the partitions that this command will be distributed to. */
    DistributionRequestBuilder forPartitions(Set<Integer> partitions);

    /** Specifies that this command will be distributed to all partitions except the local one. */
    DistributionRequestBuilder forOtherPartitions();

    /** Distributes the command as specified. */
    <T extends UnifiedRecordValue> void distribute(TypedRecord<T> command);

    /** Distributes the command as specified. */
    <T extends UnifiedRecordValue> void distribute(
        final ValueType valueType, final Intent intent, final T value, final AuthInfo authInfo);
  }

  public interface ContinuationRequestBuilder {

    /**
     * Write this command once the queue is empty. If the queue is already empty, the command will
     * be written immediately.
     */
    <T extends UnifiedRecordValue> void continueWith(TypedRecord<T> command);

    /**
     * Write this command once the queue is empty. If the queue is already empty, the command will
     * be written immediately.
     */
    <T extends UnifiedRecordValue> void continueWith(
        final ValueType valueType, final Intent intent, final T value, final AuthInfo authInfo);
  }

  private class DistributionRequest
      implements RequestBuilder, DistributionRequestBuilder, ContinuationRequestBuilder {
    final long key;
    String queue;
    Set<Integer> partitions = routingInfo.desiredPartitions();

    public DistributionRequest(final long key) {
      this.key = key;
    }

    @Override
    public DistributionRequest unordered() {
      queue = null;
      return this;
    }

    @Override
    public DistributionRequest inQueue(final String queue) {
      this.queue = Objects.requireNonNull(queue);
      return this;
    }

    @Override
    public ContinuationRequestBuilder afterQueue(final String queue) {
      this.queue = Objects.requireNonNull(queue);
      return this;
    }

    @Override
    public DistributionRequestBuilder forPartition(final int partition) {
      partitions = Set.of(partition);
      return this;
    }

    @Override
    public DistributionRequestBuilder forPartitions(final Set<Integer> partitions) {
      this.partitions = Objects.requireNonNull(partitions);
      return this;
    }

    @Override
    public DistributionRequestBuilder forOtherPartitions() {
      partitions = routingInfo.desiredPartitions();
      return this;
    }

    @Override
    public <T extends UnifiedRecordValue> void distribute(final TypedRecord<T> command) {
      distributeCommand(
          queue,
          key,
          command.getValueType(),
          command.getIntent(),
          command.getValue(),
          command.getAuthInfo(),
          partitions);
    }

    @Override
    public <T extends UnifiedRecordValue> void distribute(
        final ValueType valueType, final Intent intent, final T value, final AuthInfo authInfo) {
      distributeCommand(
          queue,
          key,
          Objects.requireNonNull(valueType),
          Objects.requireNonNull(intent),
          Objects.requireNonNull(value),
          authInfo,
          partitions);
    }

    @Override
    public <T extends UnifiedRecordValue> void continueWith(final TypedRecord<T> command) {
      requestContinuation(
          queue,
          key,
          command.getValueType(),
          command.getIntent(),
          command.getValue(),
          command.getAuthInfo());
    }

    @Override
    public <T extends UnifiedRecordValue> void continueWith(
        final ValueType valueType, final Intent intent, final T value, final AuthInfo authInfo) {
      requestContinuation(queue, key, valueType, intent, value, authInfo);
    }
  }
}
