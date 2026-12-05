/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import java.time.Duration;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.springframework.util.unit.DataSize;

/**
 * Configuration of the system partition: a Raft partition of its own, replicated on every broker
 * and separate from the data partitions. It runs no engine, no exporters and no state database.
 */
@NullMarked
public final class SystemPartitionCfg implements ConfigurationEntry {
  public static final DataSize DEFAULT_LOG_SEGMENT_SIZE = DataSize.ofMegabytes(32);
  public static final Duration DEFAULT_ELECTION_TIMEOUT = Duration.ofMillis(2500);
  public static final Duration DEFAULT_HEARTBEAT_INTERVAL = Duration.ofMillis(250);

  private static final String SEGMENT_SIZE_ERROR_MSG =
      "Expected the system partition's log segment size (%s) to be at least the max message size"
          + " (%s), as one entry has to fit in one segment.";
  private static final String MIN_DURATION_ERROR_MSG =
      "Expected the system partition's %s (%s) to be at least 1ms.";
  private static final String ELECTION_TIMEOUT_ERROR_MSG =
      "Expected the system partition's election timeout (%s) to be greater than its heartbeat"
          + " interval (%s).";

  private boolean enabled = false;
  private DataSize logSegmentSize = DEFAULT_LOG_SEGMENT_SIZE;
  private Duration electionTimeout = DEFAULT_ELECTION_TIMEOUT;
  private Duration heartbeatInterval = DEFAULT_HEARTBEAT_INTERVAL;
  private boolean priorityElectionEnabled = true;

  @Override
  public void init(final BrokerCfg globalConfig, final String brokerBase) {
    if (!enabled) {
      return;
    }

    final var maxMessageSize = globalConfig.getNetwork().getMaxMessageSize();
    if (logSegmentSize.compareTo(maxMessageSize) < 0) {
      throw new IllegalArgumentException(
          SEGMENT_SIZE_ERROR_MSG.formatted(logSegmentSize, maxMessageSize));
    }

    if (heartbeatInterval.toMillis() < 1) {
      throw new IllegalArgumentException(
          MIN_DURATION_ERROR_MSG.formatted("heartbeat interval", heartbeatInterval));
    }

    if (electionTimeout.toMillis() < 1) {
      throw new IllegalArgumentException(
          MIN_DURATION_ERROR_MSG.formatted("election timeout", electionTimeout));
    }

    if (electionTimeout.compareTo(heartbeatInterval) <= 0) {
      throw new IllegalArgumentException(
          ELECTION_TIMEOUT_ERROR_MSG.formatted(electionTimeout, heartbeatInterval));
    }
  }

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
  public int hashCode() {
    return Objects.hash(
        enabled, logSegmentSize, electionTimeout, heartbeatInterval, priorityElectionEnabled);
  }

  @Override
  public boolean equals(final @Nullable Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    final SystemPartitionCfg that = (SystemPartitionCfg) o;
    return enabled == that.enabled
        && Objects.equals(logSegmentSize, that.logSegmentSize)
        && Objects.equals(electionTimeout, that.electionTimeout)
        && Objects.equals(heartbeatInterval, that.heartbeatInterval)
        && priorityElectionEnabled == that.priorityElectionEnabled;
  }

  @Override
  public String toString() {
    return "SystemPartitionCfg{"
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
