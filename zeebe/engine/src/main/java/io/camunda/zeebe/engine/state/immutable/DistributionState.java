/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.immutable;

import io.camunda.zeebe.engine.state.distribution.DistributionMetadata;
import io.camunda.zeebe.engine.state.distribution.DistributionReference;
import io.camunda.zeebe.engine.state.distribution.PersistedCommandDistribution;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook.Trigger;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import java.util.List;
import java.util.Optional;

public interface DistributionState {

  /**
   * Returns whether there are any retriable distributions for a given key.
   *
   * @param distributionKey the key of the distribution
   * @return true if there are retriable distributions for the given key, otherwise false
   */
  boolean hasRetriableDistribution(long distributionKey);

  /**
   * Returns whether there are any pending distributions for a given key.
   *
   * @param distributionKey the key of the distribution
   * @return true if there are pending distributions for the given key, otherwise false
   */
  boolean hasPendingDistribution(long distributionKey);

  /**
   * Returns whether a specific distribution for a specific partition is retriable.
   *
   * @param distributionKey the key of the distribution that may be retriable
   * @param partition the id of the partition for which the distribution might be retriable
   * @return {@code true} if the specific retriable distribution exists, otherwise {@code false}.
   */
  boolean hasRetriableDistribution(long distributionKey, int partition);

  /**
   * Returns whether a specific distribution for a specific partition is queued.
   *
   * @param queueId the id of the queue
   * @param distributionKey the key of the distribution that may be queued
   * @param partition the id of the partition for which the distribution might be queued
   * @return {@code true} if the specific queued distribution exists, otherwise {@code false}.
   */
  boolean hasQueuedDistribution(String queueId, long distributionKey, int partition);

  /**
   * Returns whether a specific distribution for a specific partition is pending.
   *
   * @param distributionKey the key of the distribution that may be pending
   * @param partition the id of the partition for which the distribution might be pending
   * @return {@code true} if the specific pending distribution exists, otherwise {@code false}.
   */
  boolean hasPendingDistribution(long distributionKey, int partition);

  /** Returns whether the given distribution finished, i.e. FINISHED removed it from the state. */
  boolean isFinished(long distributionKey);

  /**
   * Returns the {@link CommandDistributionRecord} for the given distribution key. This method takes
   * a partition id. This is only used to set the partition property in the {@link
   * CommandDistributionRecord}. Doing so allows us to return a whole record, without the need to
   * remember setting the partition everytime this method is called.
   *
   * @param distributionKey the key of the distribution
   * @param partition the partition to distribute to
   * @return an new instance of the {@link CommandDistributionRecord}
   */
  CommandDistributionRecord getCommandDistributionRecord(long distributionKey, int partition);

  /**
   * Returns the {@link DistributionMetadata} persisted for a specific distribution and target
   * partition. Metadata is written by {@link
   * io.camunda.zeebe.engine.state.mutable.MutableDistributionState} and removed when the retriable
   * entry is removed.
   *
   * @param distributionKey the key of the distribution
   * @param partition the target partition of the distribution
   * @return an {@link Optional} containing the metadata if present, otherwise empty
   */
  Optional<DistributionMetadata> getDistributionMetadata(long distributionKey, int partition);

  /**
   * Visits each persisted command distribution {@link PersistedCommandDistribution}
   *
   * @param visitor Each distribution is visited by this visitor
   */
  void foreachCommandDistribution(CommandDistributionVisitor visitor);

  /**
   * Visits each persisted retriable distribution, providing both the key of that distribution and
   * the {@link CommandDistributionRecord}.
   *
   * <p>Note that a new instance of the record is provided for each visit, so the visitor does not
   * have to make a copy when long term access is needed.
   *
   * @param visitor Each retriable distribution is visited by this visitor
   */
  void foreachRetriableDistribution(PendingDistributionVisitor visitor);

  /**
   * Visits each persisted pending distribution, providing both the key of that distribution and the
   * {@link CommandDistributionRecord}.
   *
   * <p>Note that a new instance of the record is provided for each visit, so the visitor does not
   * have to make a copy when long term access is needed.
   *
   * @param visitor Each pending distribution is visited by this visitor
   */
  void foreachPendingDistribution(PendingDistributionVisitor visitor);

  /**
   * Returns the distribution key at the head of the queue for the given partition.
   *
   * @param queue the queue to look up
   * @param partition the partition id within the queue
   * @return the distribution key at the head of the queues or an empty optional if there is no
   *     queued distribution for that queue and partition.
   */
  Optional<Long> getNextQueuedDistributionKey(String queue, int partition);

  /**
   * Returns the queue for the given distribution or an empty optional if this distribution was not
   * queued.
   */
  Optional<String> getQueueIdForDistribution(long distributionKey);

  /**
   * Returns a copy of the hook of the given distribution for the given trigger, the command to
   * write once the distribution reaches the trigger, or an empty optional if there is none.
   */
  Optional<CommandDistributionHook> getHook(long distributionKey, Trigger trigger);

  /** Returns whether any partition has yet to complete the given distribution. */
  boolean hasPendingCompletion(long distributionKey);

  /** Returns whether the given partition has yet to complete the given distribution. */
  boolean hasPendingCompletion(long distributionKey, int partition);

  /**
   * Whether the partition has not acknowledged the distribution yet or its completion is pending.
   */
  boolean hasPendingPartition(long distributionKey, int partition);

  /**
   * Returns the reference id stored for the given distribution key, if any, see {@link
   * DistributionReference#toId}. Callers pass a receiver's distribution key: for a distribution
   * this partition started, the entry exists until {@code COMPLETED}; whether its own share is
   * still deferred is answered by its pending completion.
   */
  Optional<String> getReferenceId(long distributionKey);

  /**
   * Returns the keys of all distributions with the given reference on this partition, in ascending
   * order: distributions this partition started, until COMPLETED, and distributions it received and
   * deferred completing, until it completes them.
   */
  List<Long> getDistributionKeys(DistributionReference reference);

  /**
   * Returns whether there are any queued distributions for the given queue.
   *
   * @param queue the queue to look up
   * @return true if there are queued distributions for the given queue, otherwise false
   */
  boolean hasQueuedDistributions(String queue);

  /** Visits each continuation command registered for the given queue. */
  void forEachContinuationCommand(String queue, ContinuationCommandVisitor consumer);

  /**
   * Returns the continuation command for the given key and queue or null if no such command exists.
   */
  CommandDistributionRecord getContinuationRecord(String queue, long key);

  /** This visitor can visit pending distributions of {@link CommandDistributionRecord}. */
  @FunctionalInterface
  interface PendingDistributionVisitor {

    /**
     * Visits a pending distribution.
     *
     * @param distributionKey The key of the pending distribution
     * @param pendingDistribution The pending distribution itself as command distribution record
     * @return true if the visitor should continue visiting, false if it should stop
     */
    boolean visit(final long distributionKey, final CommandDistributionRecord pendingDistribution);
  }

  /** This visitor can visit pending distributions of {@link CommandDistributionRecord}. */
  @FunctionalInterface
  interface CommandDistributionVisitor {
    boolean visit(
        final long distributionKey, final PersistedCommandDistribution pendingDistribution);
  }

  @FunctionalInterface
  interface ContinuationCommandVisitor {
    /** Visits a registered continuation command. */
    void visit(final long key);
  }
}
