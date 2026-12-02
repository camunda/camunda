/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration;

import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.journal.file.SegmentedJournalBuilder;
import java.time.Duration;
import org.slf4j.Logger;
import org.springframework.util.unit.DataSize;

public class DiskCfg implements ConfigurationEntry {

  private static final Logger LOG = Loggers.SYSTEM_LOGGER;

  private static final boolean DEFAULT_DISK_MONITORING_ENABLED = true;
  private static final DataSize DISABLED_DISK_FREESPACE = DataSize.ofBytes(0);
  private static final Duration DEFAULT_DISK_USAGE_MONITORING_DELAY = Duration.ofSeconds(1);
  private boolean enableMonitoring = DEFAULT_DISK_MONITORING_ENABLED;
  private Duration monitoringInterval = DEFAULT_DISK_USAGE_MONITORING_DELAY;
  private FreeSpaceCfg freeSpace = new FreeSpaceCfg();
  private Duration slowFlushThreshold = SegmentedJournalBuilder.DEFAULT_SLOW_FLUSH_THRESHOLD;
  private HealthProbeCfg healthProbe = new HealthProbeCfg();

  @Override
  public void init(final BrokerCfg globalConfig, final String brokerBase) {
    freeSpace.init(globalConfig, brokerBase);
    // anything shorter would log almost every journal flush
    requireAtLeast("data.disk.slowFlushThreshold", slowFlushThreshold, Duration.ofMillis(1));
    // a misconfigured interval would otherwise run thousands of fsyncs per second
    requireAtLeast(
        "data.disk.healthProbe.interval", healthProbe.getInterval(), Duration.ofSeconds(1));

    if (!enableMonitoring) {
      LOG.info(
          "Disk usage monitoring is disabled, setting required freespace to {}",
          DISABLED_DISK_FREESPACE);
      freeSpace.setReplication(DISABLED_DISK_FREESPACE);
      freeSpace.setProcessing(DISABLED_DISK_FREESPACE);
    }
  }

  public boolean isEnableMonitoring() {
    return enableMonitoring;
  }

  public void setEnableMonitoring(final boolean enableMonitoring) {
    this.enableMonitoring = enableMonitoring;
  }

  public Duration getMonitoringInterval() {
    return monitoringInterval;
  }

  public void setMonitoringInterval(final Duration monitoringInterval) {
    this.monitoringInterval = monitoringInterval;
  }

  public FreeSpaceCfg getFreeSpace() {
    return freeSpace;
  }

  public void setFreeSpace(final FreeSpaceCfg freeSpace) {
    this.freeSpace = freeSpace;
  }

  /** Disk health probe fsyncs and journal flushes taking longer than this are logged as slow. */
  public Duration getSlowFlushThreshold() {
    return slowFlushThreshold;
  }

  public void setSlowFlushThreshold(final Duration slowFlushThreshold) {
    this.slowFlushThreshold = slowFlushThreshold;
  }

  public HealthProbeCfg getHealthProbe() {
    return healthProbe;
  }

  public void setHealthProbe(final HealthProbeCfg healthProbe) {
    this.healthProbe = healthProbe;
  }

  @Override
  public String toString() {
    return "DiskCfg{"
        + "enableMonitoring="
        + enableMonitoring
        + ", freeSpace="
        + freeSpace
        + ", slowFlushThreshold="
        + slowFlushThreshold
        + ", healthProbe="
        + healthProbe
        + '}';
  }

  private static void requireAtLeast(
      final String property, final Duration value, final Duration minimum) {
    if (value == null || value.compareTo(minimum) < 0) {
      throw new IllegalArgumentException(
          "Expected %s to be at least %s, but was %s".formatted(property, minimum, value));
    }
  }

  /**
   * Periodically writes a small file in the runtime directory and measures how long it takes to
   * fsync it, independently of the load on the broker. Runs only when {@link #isEnableMonitoring()}
   * is set; fsyncs slower than {@link #getSlowFlushThreshold()} are logged.
   */
  public static class HealthProbeCfg implements ConfigurationEntry {

    private static final Duration DEFAULT_INTERVAL = Duration.ofSeconds(30);

    private Duration interval = DEFAULT_INTERVAL;

    public Duration getInterval() {
      return interval;
    }

    public void setInterval(final Duration interval) {
      this.interval = interval;
    }

    @Override
    public String toString() {
      return "HealthProbeCfg{" + "interval=" + interval + '}';
    }
  }

  public static class FreeSpaceCfg implements ConfigurationEntry {

    private static final DataSize DEFAULT_PROCESSING_FREESPACE = DataSize.ofGigabytes(2);
    private static final DataSize DEFAULT_REPLICATION_FREESPACE = DataSize.ofGigabytes(1);
    private DataSize processing = DEFAULT_PROCESSING_FREESPACE;
    private DataSize replication = DEFAULT_REPLICATION_FREESPACE;

    public DataSize getProcessing() {
      return processing;
    }

    public void setProcessing(final DataSize processing) {
      this.processing = processing;
    }

    public DataSize getReplication() {
      return replication;
    }

    public void setReplication(final DataSize replication) {
      this.replication = replication;
    }

    @Override
    public String toString() {
      return "FreeSpaceCfg{"
          + "processing='"
          + processing
          + '\''
          + ", replication='"
          + replication
          + '\''
          + '}';
    }
  }
}
