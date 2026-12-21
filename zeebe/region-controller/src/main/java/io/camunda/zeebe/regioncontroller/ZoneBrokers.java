/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.regioncontroller;

import io.atomix.cluster.MemberId;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;

/**
 * The expected brokers of a zone, the ones the cluster configuration lists, with their health in
 * the SWIM view of the detector. The control zone is the tiebreaker region: it is reported like any
 * zone, but it holds no data, so its loss is no data region loss.
 */
@NullMarked
public record ZoneBrokers(String zone, boolean control, Map<MemberId, BrokerHealth> brokers) {

  public ZoneBrokers {
    brokers = Map.copyOf(brokers);
  }

  public Set<MemberId> expected() {
    return brokers.keySet();
  }

  public Set<MemberId> alive() {
    return brokers.entrySet().stream()
        .filter(broker -> broker.getValue() == BrokerHealth.ALIVE)
        .map(Map.Entry::getKey)
        .collect(Collectors.toUnmodifiableSet());
  }

  /**
   * Returns true if every expected broker is dead. A suspect broker keeps the zone, and so does a
   * single alive one: losing some brokers of a zone is not losing the zone.
   */
  public boolean isLost() {
    return !brokers.isEmpty()
        && brokers.values().stream().allMatch(health -> health == BrokerHealth.DEAD);
  }
}
