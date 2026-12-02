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
   * fsync it. The probe runs only when disk monitoring is enabled
   */
  private Duration interval = Duration.ofSeconds(30);

  /**
   * Disk health probe fsyncs and journal flushes that take longer than this are logged as slow. A
   * probe still running after this time is reported on every interval until it completes.
   */
  private Duration slowThreshold = Duration.ofSeconds(1);

  public Duration getInterval() {
    return interval;
  }

  public void setInterval(final Duration interval) {
    this.interval = interval;
  }

  public Duration getSlowThreshold() {
    return slowThreshold;
  }

  public void setSlowThreshold(final Duration slowThreshold) {
    this.slowThreshold = slowThreshold;
  }
}
