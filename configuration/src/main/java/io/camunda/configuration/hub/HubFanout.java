/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.hub;

import java.time.Duration;
import org.jspecify.annotations.NullMarked;

/** How the fan-out client polls the feed of Hub. Cluster-wide, like the base URL of Hub. */
@NullMarked
public class HubFanout {

  /** How long a poll waits on Hub for the next event before it returns empty. */
  private Duration pollWait = Duration.ofSeconds(30);

  /** How long the client waits before it polls again after a failed poll. */
  private Duration backoff = Duration.ofSeconds(5);

  public Duration getPollWait() {
    return pollWait;
  }

  public void setPollWait(final Duration pollWait) {
    this.pollWait = pollWait;
  }

  public Duration getBackoff() {
    return backoff;
  }

  public void setBackoff(final Duration backoff) {
    this.backoff = backoff;
  }

  @Override
  public String toString() {
    return "HubFanout{pollWait=" + pollWait + ", backoff=" + backoff + '}';
  }
}
