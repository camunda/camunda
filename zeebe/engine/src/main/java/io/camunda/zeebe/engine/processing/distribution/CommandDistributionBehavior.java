/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.distribution;

import io.camunda.zeebe.engine.Loggers;
import io.camunda.zeebe.engine.metrics.DistributionMetrics;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.SideEffectWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedCommandWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.distribution.DistributionQueue;
import io.camunda.zeebe.engine.state.distribution.DistributionReference;
import io.camunda.zeebe.engine.state.immutable.DistributionState;
import io.camunda.zeebe.engine.state.immutable.DistributionState.PendingDistributionVisitor;
import io.camunda.zeebe.engine.state.routing.RoutingInfo;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook.Trigger;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.record.RecordMetadataDecoder;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.stream.api.InterPartitionCommandSender;
import io.camunda.zeebe.stream.api.ReadonlyStreamProcessorContext;
import io.camunda.zeebe.stream.api.StreamClock.ControllableStreamClock;
import io.camunda.zeebe.stream.api.StreamProcessorLifecycleAware;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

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

  private static final Logger LOG = Loggers.ENGINE_PROCESSING_LOGGER;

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
  private final CommandDistributionRecord commandDistributionDeferral =
      new CommandDistributionRecord();
  private final CommandDistributionRecord commandDistributionCompletePartition =
      new CommandDistributionRecord();
  private final CommandDistributionRecord commandDistributionFinish =
      new CommandDistributionRecord();

  private final DistributionMetrics distributionMetrics;
  private final Writers writers;
  private final ControllableStreamClock clock;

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
   *     completed. The key stays reserved until the distribution's COMPLETED, which can come after
   *     its FINISHED. Additionally, the key determines the order in which the commands are
   *     distributed if they are distributed ordered, i.e. a queue is specified.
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
   * @param valueType the type of the command to distribute
   * @param intent the intent of the command to distribute
   * @param value the value of the command to distribute
   * @param authInfo Auth info that will be attached to the distributed command, for receiving
   *     partitions to check authorizations. May be null to not distribute any auth info.
   * @param operationReference the operation reference of the command that initiated the
   *     distribution, carried over so that records written on receiving partitions can be
   *     correlated back to the client's operation
   * @param options how to distribute the command
   */
  private <T extends UnifiedRecordValue> void distributeCommand(
      final long distributionKey,
      final ValueType valueType,
      final Intent intent,
      final T value,
      final AuthInfo authInfo,
      final long operationReference,
      final DistributionOptions options) {
    if (options.receivers().isEmpty() && options.deferral().isNone()) {
      // neither another partition nor this one has work left, so all of them are done already
      triggerHook(distributionKey, options.hooks().onAllAcknowledged());
      triggerHook(distributionKey, options.hooks().onAllCompleted());
      return;
    }

    final var distributionRecord =
        startDistribution(
            distributionKey, valueType, intent, value, authInfo, operationReference, options);
    if (!options.deferral().isNone()) {
      defer(
          distributionKey,
          DistributionReference.of(valueType, intent, options.deferral().referenceKey()));
    }

    if (options.receivers().isEmpty()) {
      // no receiver will acknowledge, so finish right away
      finishCommand(distributionKey, valueType, intent, options.queue());
    } else {
      options
          .receivers()
          .forEach(
              partition -> distributeToPartition(partition, distributionRecord, distributionKey));
    }

    getMetrics().startedDistribution();
    getMetrics().addActiveDistribution();
  }

  private Set<Integer> receivingPartitions(final Set<Integer> partitions) {
    return partitions.stream()
        .filter(partition -> partition != currentPartitionId)
        .collect(Collectors.toSet());
  }

  private <T extends UnifiedRecordValue> CommandDistributionRecord startDistribution(
      final long distributionKey,
      final ValueType valueType,
      final Intent intent,
      final T value,
      final AuthInfo authInfo,
      final long operationReference,
      final DistributionOptions options) {
    commandDistributionStarted.reset();

    final var distributionRecord =
        commandDistributionStarted
            .setQueueId(options.queue())
            .setPartitionId(currentPartitionId)
            .setValueType(valueType)
            .setIntent(intent)
            .setCommandValue(value)
            .setOperationReference(operationReference);

    if (authInfo != null) {
      distributionRecord.setAuthInfo(authInfo);
    }

    options.hooks().forEach(distributionRecord::addHook);
    stateWriter.appendFollowUpEvent(
        distributionKey, CommandDistributionIntent.STARTED, distributionRecord);
    return distributionRecord;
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
      final var operationReference = distributionRecord.getOperationReference();

      sideEffectWriter.appendSideEffect(
          () -> {
            interPartitionCommandSender.sendCommand(
                partition,
                valueType,
                intent,
                distributionKey,
                commandValue,
                authInfo,
                operationReference);
          });
    }
  }

  /**
   * Acknowledges that a command was distributed to another partition successfully.
   *
   * @param command the command that was distributed
   */
  public <T extends UnifiedRecordValue> void acknowledgeCommand(final TypedRecord<T> command) {
    acknowledgeCommand(command, Deferral.none());
  }

  /**
   * Acknowledges that a command was distributed to another partition successfully. A deferral first
   * defers this partition's completion of the work that the command starts here: the distributing
   * partition writes COMPLETED only after this partition completed it with {@link
   * #completeDeferral}. The acknowledgement tells the distributing partition whether this partition
   * deferred. Deferring the same work again does nothing. The distributing partition defers with
   * {@link DistributionRequestBuilder#deferCompletion(long)} instead.
   *
   * <p><b>A feature that defers MUST eventually call {@link #completeDeferral} for the deferred
   * work.</b> Otherwise the distribution never completes, its onAllCompleted hook never runs, and
   * its state is never cleaned up.
   *
   * <p>If the distribution's completion is already deferred for other work, this logs an error,
   * keeps the existing deferral and still acknowledges, so the distribution is not blocked. The
   * trade-off: the distribution, and its onAllCompleted hook, completes once the existing
   * deferral's work is completed, regardless of the newly given work.
   *
   * <p>The receiver must process a redistributed command idempotently and may only defer work that
   * processing this command started. Deferring on a retry after an earlier plain acknowledgement
   * lets the distribution complete before that work: the late acknowledgement and completion are
   * rejected as not found.
   *
   * @param command the command that was distributed
   * @param deferral the work this partition defers completing, or {@link Deferral#none()} to not
   *     defer
   * @throws IllegalStateException if it defers but the command is not a distributed one
   */
  public <T extends UnifiedRecordValue> void acknowledgeCommand(
      final TypedRecord<T> command, final Deferral deferral) {
    final long distributionKey = command.getKey();
    if (!deferral.isNone()) {
      if (!command.isCommandDistributed()) {
        throw new IllegalStateException(
            "Expected to defer completing a distributed command, but command %d with intent %s %s was not distributed"
                .formatted(distributionKey, command.getValueType(), command.getIntent()));
      }
      defer(
          distributionKey,
          DistributionReference.of(
              command.getValueType(), command.getIntent(), deferral.referenceKey()));
    }

    // ACKNOWLEDGE must be a new record as it is transmitted as a side effect
    final var acknowledgeRecord =
        new CommandDistributionRecord()
            .setPartitionId(currentPartitionId)
            .setValueType(command.getValueType())
            .setIntent(command.getIntent())
            .setCompletionDeferred(distributionState.getReferenceId(distributionKey).isPresent());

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

  /**
   * Records the deferral unless the distribution is already deferred; a different deferral id is
   * logged and ignored, see {@link #acknowledgeCommand(TypedRecord, Deferral)} for the trade-off.
   */
  private void defer(final long distributionKey, final DistributionReference reference) {
    final var existingDeferralId = distributionState.getReferenceId(distributionKey);
    if (existingDeferralId.isEmpty()) {
      stateWriter.appendFollowUpEvent(
          distributionKey,
          CommandDistributionIntent.COMPLETION_DEFERRED,
          deferralRecord(reference));
      return;
    }

    final var isOtherWork = !existingDeferralId.get().equals(reference.toId());
    if (isOtherWork) {
      LOG.error(
          "Expected to defer completing distribution {} with id '{}', but it is already deferred with id '{}'. Keeping the existing deferral, so the distribution completes once that work is completed.",
          distributionKey,
          reference.toId(),
          existingDeferralId.get());
    }
  }

  /**
   * Returns the key of a distribution with the given reference that this partition started, from
   * STARTED until COMPLETED is written: until then some partition, this one included, still has to
   * acknowledge it or complete its work. Finds only distributions started with a reference, see
   * {@link DistributionRequestBuilder#deferCompletion(long)}.
   *
   * <p>Returns only distributions that this partition started, never ones it received: as a
   * receiver of another partition's distribution, this partition defers under the same reference
   * id, and such a deferral is not a distribution this partition is still distributing.
   *
   * <p>The distribution is no longer found once COMPLETED is written, before its onAllCompleted
   * command is processed. A feature that must reject conflicting requests until its final step ran
   * covers that window with its own state.
   *
   * @param reference the distributed command's value type and intent, and the reference key, see
   *     {@link DistributionReference#of(ValueType, Intent, long)}
   */
  public Optional<Long> findDistributionByReference(final DistributionReference reference) {
    return distributionState.getDistributionKeys(reference).stream()
        .filter(this::isStartedHere)
        .findFirst();
  }

  /**
   * Completes the work with the given reference key that this partition deferred for distributions
   * of the given command, see {@link #acknowledgeCommand(TypedRecord, Deferral)}: for each such
   * distribution, the distributing partition can write COMPLETED. Does nothing if no such work is
   * deferred.
   *
   * <p><b>Every feature that defers MUST eventually call this for the deferred work</b>, also when
   * the work fails or is cancelled. Otherwise the distribution never completes, its onAllCompleted
   * hook never runs, and its state is never cleaned up.
   *
   * <p><b>Only deferrals that exist when this is called are completed.</b> A call before the work
   * is deferred does nothing, nothing reports the miss, and the later deferral is never completed,
   * so the distribution hangs. Typical trap: the work finishes in the same processing step and a
   * shared "work finished" hook calls this before {@code acknowledgeCommand(command,
   * Deferral.of(key))} defers. On a receiver, defer only work that is still running after
   * processing, otherwise acknowledge with {@link Deferral#none()}. On the distributing partition,
   * which may defer even without work left, call this only after {@code distribute(...)}.
   *
   * <p>Completes every deferral of this partition with this reference: its own deferral of a
   * distribution it started and its deferrals as a receiver of other partitions' distributions
   * alike. Distributions of the same command must therefore share a reference key only if they wait
   * for the same work.
   *
   * <p>Its own share completes right away, in this processing step: if all other partitions are
   * done, this step writes COMPLETED and the onAllCompleted command too. Each receiver's share is
   * reported with one command. Features should keep the number of distributions waiting on the same
   * work small, e.g. by rejecting re-requests while the work is open.
   *
   * @param valueType the value type of the distributed command
   * @param intent the intent of the distributed command
   * @param referenceKey the feature's identifier of the deferred work
   */
  public void completeDeferral(
      final ValueType valueType, final Intent intent, final long referenceKey) {
    final var reference = DistributionReference.of(valueType, intent, referenceKey);
    final var deferredDistributionKeys =
        distributionState.getDistributionKeys(reference).stream()
            .filter(this::isDeferredHere)
            .toList();
    for (final long distributionKey : deferredDistributionKeys) {
      stateWriter.appendFollowUpEvent(
          distributionKey, CommandDistributionIntent.DEFERRAL_COMPLETED, deferralRecord(reference));
      commandDistributionCompletePartition.reset();
      commandDistributionCompletePartition
          .setDistributionKey(distributionKey)
          .setPartitionId(currentPartitionId)
          .setValueType(valueType)
          .setIntent(intent);
      if (isStartedHere(distributionKey)) {
        onCompletePartition(distributionKey, commandDistributionCompletePartition);
      } else {
        commandWriter.appendNewCommand(
            CommandDistributionIntent.COMPLETE_PARTITION, commandDistributionCompletePartition);
      }
    }
  }

  private boolean isStartedHere(final long distributionKey) {
    return Protocol.decodePartitionId(distributionKey) == currentPartitionId;
  }

  /**
   * Whether this partition deferred completing the distribution: as a receiver, or for a
   * distribution it started while its own completion is pending. A distribution started here keeps
   * its reference until COMPLETED, also after its own share completed.
   */
  private boolean isDeferredHere(final long distributionKey) {
    return !isStartedHere(distributionKey)
        || distributionState.hasPendingCompletion(distributionKey, currentPartitionId);
  }

  private CommandDistributionRecord deferralRecord(final DistributionReference reference) {
    commandDistributionDeferral.reset();
    return commandDistributionDeferral
        .setPartitionId(currentPartitionId)
        .setValueType(reference.valueType())
        .setIntent(reference.intent())
        .setReferenceKey(reference.referenceKey());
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
      final long distributionKey, final CommandDistributionRecord partitionRecord) {
    final var partitionId = partitionRecord.getPartitionId();
    final var queueId = distributionState.getQueueIdForDistribution(distributionKey);

    // finish the distribution for the partition that acknowledged the distribution
    stateWriter.appendFollowUpEvent(
        distributionKey, CommandDistributionIntent.ACKNOWLEDGED, partitionRecord);

    getMetrics().removeInflightDistribution(partitionId, queueId.orElse(null));
    getMetrics().removePendingDistribution(partitionId, queueId.orElse(null));

    // Distribute next in queue if the distribution was part of a queue
    queueId.ifPresent(queue -> distributeNextInQueue(queue, partitionId));

    // Finish the distribution if there are no more pending distributions
    if (!distributionState.hasPendingDistribution(distributionKey)) {
      finishCommand(
          distributionKey,
          partitionRecord.getValueType(),
          partitionRecord.getIntent(),
          queueId.orElse(null));
    }
  }

  private void finishCommand(
      final long distributionKey,
      final ValueType valueType,
      final Intent intent,
      final @Nullable String queueId) {
    commandDistributionFinish.reset();
    commandWriter.appendFollowUpCommand(
        distributionKey,
        CommandDistributionIntent.FINISH,
        commandDistributionFinish
            .setPartitionId(currentPartitionId)
            .setValueType(valueType)
            .setIntent(intent)
            .setQueueId(queueId));
  }

  public void onFinish(
      final long distributionKey, final CommandDistributionRecord distributionRecord) {

    Optional.ofNullable(distributionRecord.getQueueId()).ifPresent(this::continueAfterQueue);

    // read before FINISHED, as it removes the hook
    final var onAllAcknowledged =
        distributionState.getHook(distributionKey, Trigger.ALL_ACKNOWLEDGED).orElse(null);
    stateWriter.appendFollowUpEvent(
        distributionKey, CommandDistributionIntent.FINISHED, distributionRecord);
    triggerHook(distributionKey, onAllAcknowledged);

    // otherwise the last partition's completion completes it, see onCompletePartition
    if (!distributionState.hasPendingCompletion(distributionKey)) {
      completeDistribution(distributionKey, distributionRecord);
    }

    getMetrics().removeActiveDistribution();
  }

  /**
   * Handles a partition's completion report (COMPLETE_PARTITION), or the distributing partition
   * completing its own share: it completed the work the distributed command started there. The
   * caller ensures the partition's distribution or completion is still pending.
   */
  public void onCompletePartition(
      final long distributionKey, final CommandDistributionRecord partitionRecord) {
    if (distributionState.hasPendingDistribution(
        distributionKey, partitionRecord.getPartitionId())) {
      // the partition's COMPLETE_PARTITION overtook its deferred ACK: acknowledge it first
      onAcknowledgeDistribution(
          distributionKey,
          new CommandDistributionRecord()
              .setPartitionId(partitionRecord.getPartitionId())
              .setValueType(partitionRecord.getValueType())
              .setIntent(partitionRecord.getIntent())
              .setCompletionDeferred(true));
    }
    stateWriter.appendFollowUpEvent(
        distributionKey, CommandDistributionIntent.PARTITION_COMPLETED, partitionRecord);

    // before FINISH is processed, onFinish completes the distribution instead
    if (distributionState.isFinished(distributionKey)
        && !distributionState.hasPendingCompletion(distributionKey)) {
      completeDistribution(
          distributionKey,
          new CommandDistributionRecord()
              .setPartitionId(currentPartitionId)
              .setValueType(partitionRecord.getValueType())
              .setIntent(partitionRecord.getIntent()));
    }
  }

  /**
   * Writes COMPLETED, exactly once: on FINISH if no partition's completion is pending anymore,
   * otherwise on the last partition's completion.
   */
  private void completeDistribution(
      final long distributionKey, final CommandDistributionRecord completedRecord) {
    // read before COMPLETED, as it removes the hook
    final var onAllCompleted =
        distributionState.getHook(distributionKey, Trigger.ALL_COMPLETED).orElse(null);
    stateWriter.appendFollowUpEvent(
        distributionKey, CommandDistributionIntent.COMPLETED, completedRecord);
    triggerHook(distributionKey, onAllCompleted);
  }

  /** Triggers the given hook, if any: writes its command. */
  private void triggerHook(
      final long distributionKey, final @Nullable CommandDistributionHook hook) {
    if (hook == null) {
      return;
    }
    commandWriter.appendFollowUpCommand(distributionKey, hook.getIntent(), hook.getCommandValue());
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
            distributionRecord.getAuthInfo(),
            distributionRecord.getOperationReference());
  }

  public void foreachRetriableDistribution(final PendingDistributionVisitor consumer) {
    distributionState.foreachRetriableDistribution(consumer);
  }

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

    /**
     * Specifies the command that this partition writes once all partitions acknowledged the
     * distributed command, right after FINISHED, keyed by the distribution key. In a one-partition
     * cluster it is written right away. To act on several things, let that command fan out.
     *
     * @throws IllegalStateException if the distribution already has such a command
     */
    <T extends UnifiedRecordValue> DistributionRequestBuilder onAllAcknowledged(
        Intent intent, T value);

    /**
     * Specifies the command that this partition writes once all partitions completed the
     * distributed command, right after COMPLETED, keyed by the distribution key. In a one-partition
     * cluster it is written right away, after the onAllAcknowledged command, unless this partition
     * deferred completing the command, see {@link #deferCompletion(long)}.
     *
     * @throws IllegalStateException if the distribution already has such a command
     */
    <T extends UnifiedRecordValue> DistributionRequestBuilder onAllCompleted(
        Intent intent, T value);

    /**
     * Defers completing this partition's own work that the distributed command starts: COMPLETED is
     * written only after this partition completed it with {@link
     * CommandDistributionBehavior#completeDeferral} and the reference key. If this partition has no
     * work left, call completeDeferral right after distributing, in the same processing step.
     * <b>The feature MUST eventually call completeDeferral for this work</b>, otherwise the
     * distribution never completes and its state is never cleaned up.
     *
     * <p>Together with the distributed command's value type and intent, the reference key is the
     * distribution's reference: this partition can find the distribution by it until it completes,
     * see {@link CommandDistributionBehavior#findDistributionByReference}. The distribution key
     * must be generated on this (the distributing) partition, as the index decodes the distributing
     * partition from it: do not combine this with {@link CommandDistributionBehavior#withKey} of a
     * foreign key.
     *
     * @param referenceKey the feature's identifier of the work; the same reference key for the same
     *     command means the same work
     * @throws IllegalStateException if the distribution already has a reference key, even the same
     *     one
     */
    DistributionRequestBuilder deferCompletion(long referenceKey);

    /** Distributes the command as specified. */
    <T extends UnifiedRecordValue> void distribute(TypedRecord<T> command);

    /** Distributes the command as specified. */
    default <T extends UnifiedRecordValue> void distribute(
        final ValueType valueType, final Intent intent, final T value, final AuthInfo authInfo) {
      distribute(
          valueType, intent, value, authInfo, RecordMetadataDecoder.operationReferenceNullValue());
    }

    /**
     * Distributes the command as specified, carrying the given operation reference so records
     * written on receiving partitions can be correlated back to the client's operation.
     */
    <T extends UnifiedRecordValue> void distribute(
        final ValueType valueType,
        final Intent intent,
        final T value,
        final AuthInfo authInfo,
        final long operationReference);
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
    Hooks hooks = Hooks.NONE;
    Deferral deferral = Deferral.none();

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
    public <T extends UnifiedRecordValue> DistributionRequestBuilder onAllAcknowledged(
        final Intent intent, final T value) {
      hooks = hooks.withOnAllAcknowledged(hook(Trigger.ALL_ACKNOWLEDGED, intent, value));
      return this;
    }

    @Override
    public <T extends UnifiedRecordValue> DistributionRequestBuilder onAllCompleted(
        final Intent intent, final T value) {
      hooks = hooks.withOnAllCompleted(hook(Trigger.ALL_COMPLETED, intent, value));
      return this;
    }

    @Override
    public DistributionRequestBuilder deferCompletion(final long referenceKey) {
      if (!deferral.isNone()) {
        throw new IllegalStateException(
            "Expected at most one reference key per distribution, but it already has one");
      }
      deferral = Deferral.of(referenceKey);
      return this;
    }

    private DistributionOptions options() {
      return new DistributionOptions(queue, receivingPartitions(partitions), hooks, deferral);
    }

    private static CommandDistributionHook hook(
        final Trigger trigger, final Intent intent, final UnifiedRecordValue value) {
      return new CommandDistributionHook()
          .setTrigger(trigger)
          .setCommand(Objects.requireNonNull(intent), Objects.requireNonNull(value));
    }

    @Override
    public <T extends UnifiedRecordValue> void distribute(final TypedRecord<T> command) {
      distributeCommand(
          key,
          command.getValueType(),
          command.getIntent(),
          command.getValue(),
          command.getAuthInfo(),
          command.getOperationReference(),
          options());
    }

    @Override
    public <T extends UnifiedRecordValue> void distribute(
        final ValueType valueType,
        final Intent intent,
        final T value,
        final AuthInfo authInfo,
        final long operationReference) {
      distributeCommand(
          key,
          Objects.requireNonNull(valueType),
          Objects.requireNonNull(intent),
          Objects.requireNonNull(value),
          authInfo,
          operationReference,
          options());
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

  /**
   * How to distribute a command, as chosen on the builder.
   *
   * @param queue the queue to distribute the command in, or null if the distribution can be
   *     unordered
   * @param receivers the partitions to distribute the command to, without this one
   * @param hooks the commands to write once all partitions acknowledged or completed
   * @param deferral the work this partition defers completing, or {@link Deferral#none()}
   */
  private record DistributionOptions(
      @Nullable String queue, Set<Integer> receivers, Hooks hooks, Deferral deferral) {}

  /** The hooks of a distribution, at most one per trigger. */
  record Hooks(
      @Nullable CommandDistributionHook onAllAcknowledged,
      @Nullable CommandDistributionHook onAllCompleted) {
    static final Hooks NONE = new Hooks(null, null);

    /** Visits the present hooks. */
    void forEach(final Consumer<CommandDistributionHook> visitor) {
      if (onAllAcknowledged != null) {
        visitor.accept(onAllAcknowledged);
      }
      if (onAllCompleted != null) {
        visitor.accept(onAllCompleted);
      }
    }

    Hooks withOnAllAcknowledged(final CommandDistributionHook hook) {
      if (onAllAcknowledged != null) {
        throw new IllegalStateException(
            "Expected at most one onAllAcknowledged hook per distribution, but it already has one");
      }
      return new Hooks(hook, onAllCompleted);
    }

    Hooks withOnAllCompleted(final CommandDistributionHook hook) {
      if (onAllCompleted != null) {
        throw new IllegalStateException(
            "Expected at most one onAllCompleted hook per distribution, but it already has one");
      }
      return new Hooks(onAllAcknowledged, hook);
    }
  }
}
