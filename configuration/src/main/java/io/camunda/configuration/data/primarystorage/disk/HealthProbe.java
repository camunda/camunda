/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.data.primarystorage.disk;

import java.time.Duration;

public class HealthProbe {

  /**
   * Sets the interval at which the disk health probe writes a small file in the runtime directory
   * (or the data directory if no runtime directory is configured) and measures how long it takes to
   * fsync it. The probe runs only when disk monitoring is enabled; fsyncs slower than
   * `...disk.slow-flush-threshold` are logged. Must be at least 1s.
   */
  private Duration interval = Duration.ofSeconds(30);

  public Duration getInterval() {
    return interval;
  }

  public void setInterval(final Duration interval) {
    this.interval = interval;
  }
}
