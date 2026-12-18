/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.regioncontroller;

import io.atomix.cluster.ClusterMembershipService;
import org.jspecify.annotations.NullMarked;

/**
 * Decides from the SWIM membership view whether a zone is lost or recovered. One exists only while
 * this broker leads the system partition, for one term: its counts are local and are never carried
 * over to another leadership.
 */
@NullMarked
public final class ZoneLossDetector {

  private final ClusterMembershipService membership;
  private final long term;

  ZoneLossDetector(final ClusterMembershipService membership, final long term) {
    this.membership = membership;
    this.term = term;
  }

  /** The term of the system partition in which this broker leads and this detector runs. */
  public long term() {
    return term;
  }

  ClusterMembershipService membership() {
    return membership;
  }
}
