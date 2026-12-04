/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.mutable;

import io.camunda.zeebe.engine.state.distribution.DistributionReference;
import io.camunda.zeebe.engine.state.immutable.DistributionState;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook.Trigger;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;

public interface MutableDistributionState extends DistributionState {

  /**
   * Adds a distribution to the state
   *
   * @param distributionKey the key of the distribution
   * @param commandDistributionRecord the distribution record that needs to be stored
   */
  void addCommandDistribution(
      final long distributionKey, final CommandDistributionRecord commandDistributionRecord);

  /**
   * Adds the hook of a distribution for the hook's trigger: the command to write once the
   * distribution reaches that trigger.
   *
   * @param distributionKey the key of the distribution
   * @param hook the hook, the distribution must not have one for its trigger yet
   */
  void addHook(long distributionKey, CommandDistributionHook hook);

  /**
   * Adds that the given partition has yet to complete the work the distributed command started
   * there. Added while the distribution exists, but kept beyond it until the partition completed.
   *
   * @param distributionKey the key of the distribution
   * @param partition the partition that deferred its completion
   */
  void addPendingCompletion(long distributionKey, int partition);

  /**
   * Removes the pending completion of the given partition.
   *
   * @param distributionKey the key of the distribution
   * @param partition the partition that completed
   */
  void removePendingCompletion(long distributionKey, int partition);

  /** Adds that this partition deferred completing the given work for the given distribution. */
  void addDeferral(long distributionKey, DistributionReference deferral);

  /** Removes the deferral of the given distribution, if it has one. */
  void removeDeferral(long distributionKey);

  /** Adds that this partition started the given distribution with the given reference. */
  void addReference(long distributionKey, DistributionReference reference);

  /**
   * Removes what this partition keeps of a distribution until it completed: its onAllCompleted hook
   * and its reference, if it has them.
   *
   * @param distributionKey the key of the completed distribution
   */
  void removeCompletedDistribution(long distributionKey);

  /**
   * Removes the hook of a distribution for the given trigger, if it has one.
   *
   * @param distributionKey the key of the distribution
   * @param trigger the trigger of the hook
   */
  void removeHook(long distributionKey, Trigger trigger);

  /**
   * Removed a distribution from the state
   *
   * @param distributionKey the key of the distribution that will be removed
   */
  void removeCommandDistribution(final long distributionKey);

  /**
   * Adds a retriable distribution to the state
   *
   * @param distributionKey the key of the distribution
   * @param partition the partition for which the distribution is retriable
   */
  void addRetriableDistribution(final long distributionKey, final int partition);

  /**
   * Adds a retriable distribution to the state
   *
   * @param distributionKey the key of the distribution
   * @param partition the partition for which the distribution is retriable
   * @param startTime the start time of the distribution
   */
  void addRetriableDistribution(
      final long distributionKey, final int partition, final long startTime);

  /**
   * Removes a retriable distribution from the state
   *
   * @param distributionKey the key of the retriable distribution that will be removed
   * @param partition the partition of the retriable distribution that will be removed
   */
  void removeRetriableDistribution(final long distributionKey, final int partition);

  /**
   * Adds a pending distribution to the state
   *
   * @param distributionKey the key of the distribution
   * @param partition the partition for which the distribution is pending
   */
  void addPendingDistribution(final long distributionKey, final int partition);

  /**
   * Removes a pending distribution from the state
   *
   * @param distributionKey the key of the pending distribution that will be removed
   * @param partition the partition of the pending distribution that will be removed
   */
  void removePendingDistribution(final long distributionKey, final int partition);

  /**
   * Adds a distribution to the given queue for the given partition,
   *
   * @param queue the queue to which the distribution should be added
   * @param distributionKey the key of the distribution
   * @param partition the partition for which the distribution is queued
   */
  void enqueueCommandDistribution(
      final String queue, final long distributionKey, final int partition);

  /** Removes the queued distribution from the queue */
  void removeQueuedDistribution(String queue, int partitionId, long distributionKey);

  void addContinuationCommand(
      final long key, final CommandDistributionRecord commandDistributionRecord);

  void removeContinuationCommand(long key, String queue);
}
