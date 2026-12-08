/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metrics;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.function.Predicate;

/**
 * The sampled process instances that are started but not yet confirmed as available, in the order
 * their create responses arrived, which is roughly their start order.
 */
public final class PendingInstances {

  private final InstanceSampler sampler;
  private final LinkedBlockingQueue<PendingInstance> instances = new LinkedBlockingQueue<>();

  public PendingInstances(final InstanceSampler sampler) {
    this.sampler = sampler;
  }

  /**
   * Adds the started instance, if the sampler selects it.
   *
   * @return whether the instance is tracked
   */
  public boolean recordStart(final long processInstanceKey, final long startTimeNanos) {
    if (!sampler.registerStart(processInstanceKey)) {
      return false;
    }
    instances.add(new PendingInstance(processInstanceKey, startTimeNanos));
    return true;
  }

  /**
   * Returns the keys of the oldest pending instances, as they have been pending the longest and are
   * the most likely to be available.
   *
   * <p>With sampling, the pending set fits in one batch as long as the availability latency stays
   * below about 2500 divided by the tracked instances per second. Above that, or without sampling,
   * a stalled partition can hold the whole batch until its instances time out and delay the check
   * of instances behind it.
   */
  public List<Long> oldestKeys(final int limit) {
    return instances.stream().limit(limit).map(PendingInstance::processInstanceKey).toList();
  }

  /** Removes and returns the pending instances whose key is in {@code availableKeys}. */
  public List<PendingInstance> removeAvailable(final Collection<Long> availableKeys) {
    final var keys = Set.copyOf(availableKeys);
    return removeMatching(instance -> keys.contains(instance.processInstanceKey()));
  }

  /**
   * Removes and returns the pending instances that started more than {@code maxAgeNanos} before
   * {@code nowNanos}. All instances are checked, as the order is not strictly the start order.
   */
  public List<PendingInstance> removeOlderThan(final long nowNanos, final long maxAgeNanos) {
    return removeMatching(instance -> nowNanos - instance.startTimeNanos() > maxAgeNanos);
  }

  public int size() {
    return instances.size();
  }

  private List<PendingInstance> removeMatching(final Predicate<PendingInstance> matches) {
    final var removed = new ArrayList<PendingInstance>();
    for (final var iterator = instances.iterator(); iterator.hasNext(); ) {
      final var instance = iterator.next();
      if (matches.test(instance)) {
        iterator.remove();
        removed.add(instance);
      }
    }
    return removed;
  }

  public record PendingInstance(long processInstanceKey, long startTimeNanos) {}
}
