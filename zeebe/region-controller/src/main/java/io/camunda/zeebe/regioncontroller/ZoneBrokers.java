/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.regioncontroller;

import io.atomix.cluster.MemberId;
import java.util.Set;
import org.jspecify.annotations.NullMarked;

/**
 * The brokers of a zone: the ones the cluster configuration lists, and those of them that SWIM
 * shows reachable.
 */
@NullMarked
public record ZoneBrokers(String zone, Set<MemberId> expected, Set<MemberId> alive) {

  public ZoneBrokers {
    expected = Set.copyOf(expected);
    alive = Set.copyOf(alive);
  }
}
