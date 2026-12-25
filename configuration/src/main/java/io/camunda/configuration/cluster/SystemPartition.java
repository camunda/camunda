/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.cluster;

import java.time.Duration;
import org.jspecify.annotations.NullMarked;
import org.springframework.util.unit.DataSize;

/**
 * Experimental: the system partition is a Raft partition of its own, replicated on every broker and
 * separate from the data partitions. It runs no engine, no exporters and no state database.
 */
@NullMarked
public class SystemPartition {

  /**
   * Whether this broker runs a replica of the system partition. This is a temporary feature flag:
   * every broker of the cluster must use the same value.
   */
  private boolean enabled = false;

  /**
   * The size of the system partition's log segments. One entry has to fit in one segment. Must not
   * be smaller than the maximum message size of the cluster network.
   */
  private DataSize logSegmentSize = DataSize.ofMegabytes(32);

  /**
   * The election timeout of the system partition. If a follower does not receive a heartbeat from
   * the leader within an election timeout, it can start a new leader election. Must be greater than
   * heartbeatInterval.
   */
  private Duration electionTimeout = Duration.ofMillis(2500);

  /** The interval at which the leader of the system partition sends heartbeats to its followers. */
  private Duration heartbeatInterval = Duration.ofMillis(250);

  /**
   * When this flag is enabled, the leader election of the system partition attempts to elect the
   * broker with the highest priority as leader. This is independent of the priority election of the
   * data partitions.
   */
  private boolean priorityElectionEnabled = true;

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(final boolean enabled) {
    this.enabled = enabled;
  }

  public DataSize getLogSegmentSize() {
    return logSegmentSize;
  }

  public void setLogSegmentSize(final DataSize logSegmentSize) {
    this.logSegmentSize = logSegmentSize;
  }

  public Duration getElectionTimeout() {
    return electionTimeout;
  }

  public void setElectionTimeout(final Duration electionTimeout) {
    this.electionTimeout = electionTimeout;
  }

  public Duration getHeartbeatInterval() {
    return heartbeatInterval;
  }

  public void setHeartbeatInterval(final Duration heartbeatInterval) {
    this.heartbeatInterval = heartbeatInterval;
  }

  public boolean isPriorityElectionEnabled() {
    return priorityElectionEnabled;
  }

  public void setPriorityElectionEnabled(final boolean priorityElectionEnabled) {
    this.priorityElectionEnabled = priorityElectionEnabled;
  }

  @Override
  public String toString() {
    return "SystemPartition{"
        + "enabled="
        + enabled
        + ", logSegmentSize="
        + logSegmentSize
        + ", electionTimeout="
        + electionTimeout
        + ", heartbeatInterval="
        + heartbeatInterval
        + ", priorityElectionEnabled="
        + priorityElectionEnabled
        + '}';
  }
}
