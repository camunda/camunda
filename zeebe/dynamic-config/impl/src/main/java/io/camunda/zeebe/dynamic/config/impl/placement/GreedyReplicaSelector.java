/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.dynamic.config.impl.placement;

import io.atomix.cluster.MemberId;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/** Selects the missing replicas of one partition, in preference order within a zone. */
public final class GreedyReplicaSelector {
  private GreedyReplicaSelector() {}

  public static List<MemberId> select(
      final Collection<MemberId> brokers,
      final Set<MemberId> retained,
      final int replicationFactor,
      final Comparator<MemberId> byLoad) {
    final var eligible = new ArrayList<MemberId>(brokers.size());
    for (final var broker : brokers) {
      if (!retained.contains(broker)) {
        eligible.add(broker);
      }
    }
    // Only selected brokers change load, and none can be selected twice for this partition.
    eligible.sort(byLoad);
    return eligible.subList(0, replicationFactor - retained.size());
  }
}
