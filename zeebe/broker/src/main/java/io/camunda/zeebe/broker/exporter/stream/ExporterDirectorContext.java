/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.exporter.stream;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.exporter.repo.ExporterDescriptor;
import io.camunda.zeebe.broker.exporter.stream.ExporterDirector.ExporterInitializationInfo;
import io.camunda.zeebe.broker.system.partitions.PartitionMessagingService;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.exporter.api.context.ScheduledExecutorFactory;
import io.camunda.zeebe.logstreams.log.LogStream;
import io.camunda.zeebe.stream.api.EventFilter;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.InstantSource;
import java.util.Map;
import org.jspecify.annotations.Nullable;

public final class ExporterDirectorContext {

  public static final Duration DEFAULT_DISTRIBUTION_INTERVAL = Duration.ofSeconds(15);
  public static final int DEFAULT_MIGRATION_STATUS_SCAN_MAX_RECORDS = 100_000;
  public static final Duration DEFAULT_BACKED_UP_POSITION_POLL_INTERVAL = Duration.ofSeconds(5);

  private ScheduledExecutorFactory scheduledExecutorFactory = ScheduledExecutorFactory.UNGATED;
  private int id;
  private PartitionId partitionId;
  private LogStream logStream;
  private Map<ExporterDescriptor, ExporterInitializationInfo> descriptors;
  private ZeebeDb zeebeDb;
  private PartitionMessagingService partitionMessagingService;
  private ExporterMode exporterMode = ExporterMode.ACTIVE; // per default we export records
  private Duration distributionInterval = DEFAULT_DISTRIBUTION_INTERVAL;
  private int migrationStatusScanMaxRecords = DEFAULT_MIGRATION_STATUS_SCAN_MAX_RECORDS;
  private EventFilter positionsToSkipFilter;
  private MeterRegistry meterRegistry;
  private InstantSource clock;
  private String clusterId = "";
  private @Nullable String licenseKey;
  private String tenantName;
  private boolean receiveOnLegacySubject = true;
  private @Nullable BackedUpPositionSource backedUpPositionSource;
  private Duration backedUpPositionPollInterval = DEFAULT_BACKED_UP_POSITION_POLL_INTERVAL;

  public ScheduledExecutorFactory getScheduledExecutorFactory() {
    return scheduledExecutorFactory;
  }

  public ExporterDirectorContext scheduledExecutorFactory(final ScheduledExecutorFactory factory) {
    scheduledExecutorFactory = factory;
    return this;
  }

  public int getId() {
    return id;
  }

  public LogStream getLogStream() {
    return logStream;
  }

  public Map<ExporterDescriptor, ExporterInitializationInfo> getDescriptors() {
    return descriptors;
  }

  public ZeebeDb getZeebeDb() {
    return zeebeDb;
  }

  public PartitionMessagingService getPartitionMessagingService() {
    return partitionMessagingService;
  }

  public ExporterMode getExporterMode() {
    return exporterMode;
  }

  public Duration getDistributionInterval() {
    return distributionInterval;
  }

  public int getMigrationStatusScanMaxRecords() {
    return migrationStatusScanMaxRecords;
  }

  public EventFilter getPositionsToSkipFilter() {
    return positionsToSkipFilter;
  }

  public MeterRegistry getMeterRegistry() {
    return meterRegistry;
  }

  public InstantSource getClock() {
    return clock;
  }

  public String getClusterId() {
    return clusterId;
  }

  public @Nullable String getLicenseKey() {
    return licenseKey;
  }

  public String getTenantName() {
    return tenantName;
  }

  public boolean isReceiveOnLegacySubject() {
    return receiveOnLegacySubject;
  }

  public ExporterDirectorContext id(final int id) {
    this.id = id;
    return this;
  }

  public ExporterDirectorContext logStream(final LogStream logStream) {
    this.logStream = logStream;
    return this;
  }

  public ExporterDirectorContext descriptors(
      final Map<ExporterDescriptor, ExporterInitializationInfo> descriptors) {
    this.descriptors = descriptors;
    return this;
  }

  public ExporterDirectorContext zeebeDb(final ZeebeDb zeebeDb) {
    this.zeebeDb = zeebeDb;
    return this;
  }

  public ExporterDirectorContext meterRegistry(final MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
    return this;
  }

  public ExporterDirectorContext partitionMessagingService(
      final PartitionMessagingService messagingService) {
    partitionMessagingService = messagingService;
    return this;
  }

  public ExporterDirectorContext exporterMode(final ExporterMode exporterMode) {
    this.exporterMode = exporterMode;
    return this;
  }

  public ExporterDirectorContext distributionInterval(final Duration distributionInterval) {
    this.distributionInterval = distributionInterval;
    return this;
  }

  public ExporterDirectorContext migrationStatusScanMaxRecords(
      final int migrationStatusScanMaxRecords) {
    this.migrationStatusScanMaxRecords = migrationStatusScanMaxRecords;
    return this;
  }

  public @Nullable BackedUpPositionSource getBackedUpPositionSource() {
    return backedUpPositionSource;
  }

  public ExporterDirectorContext backedUpPositionSource(
      final @Nullable BackedUpPositionSource backedUpPositionSource) {
    this.backedUpPositionSource = backedUpPositionSource;
    return this;
  }

  public Duration getBackedUpPositionPollInterval() {
    return backedUpPositionPollInterval;
  }

  public ExporterDirectorContext backedUpPositionPollInterval(
      final Duration backedUpPositionPollInterval) {
    this.backedUpPositionPollInterval = backedUpPositionPollInterval;
    return this;
  }

  public ExporterDirectorContext positionsToSkipFilter(final EventFilter skipPositionsFilter) {
    positionsToSkipFilter = skipPositionsFilter;
    return this;
  }

  public ExporterDirectorContext clock(final InstantSource clock) {
    this.clock = clock;
    return this;
  }

  public ExporterDirectorContext clusterId(final String clusterId) {
    this.clusterId = clusterId;
    return this;
  }

  public ExporterDirectorContext licenseKey(final @Nullable String licenseKey) {
    this.licenseKey = licenseKey;
    return this;
  }

  public ExporterDirectorContext tenantName(final String tenantName) {
    this.tenantName = tenantName;
    return this;
  }

  public ExporterDirectorContext receiveOnLegacySubject(final boolean receiveOnLegacySubject) {
    this.receiveOnLegacySubject = receiveOnLegacySubject;
    return this;
  }

  public PartitionId getPartitionId() {
    return partitionId;
  }

  public ExporterDirectorContext partitionId(final PartitionId partitionId) {
    this.partitionId = partitionId;
    return this;
  }

  public enum ExporterMode {
    /**
     * ACTIVE, means it is actively running the exporting and distributes the exporter positions to
     * the followers. This mode is used on the leader side.
     */
    ACTIVE,
    /**
     * PASSIVE, means it is not actively exporting records. It is consuming the distributed exporter
     * positions and stores them in the state. This mode is used on the follower side.
     */
    PASSIVE
  }
}
