/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write;

import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.util.ObjectBuilder;
import java.time.Duration;
import java.time.InstantSource;

public record RdbmsWriterConfig(
    int partitionId,
    String physicalTenantId,
    int queueSize,
    /*
     * Maximum memory (in MB) that the execution queue can consume before flushing.
     * 0 or negative value means no memory limit (only count-based limit applies).
     */
    int queueMemoryLimit,
    /*
     * The number of batch operation items to insert in a single insert statement.
     */
    int batchOperationItemInsertBlockSize,
    /*
     * Export the batch operation items when the initial chunk records are processed. If set to
     * <code>false</code>, the batch operation items will be exported only when they have been
     * processed and are completed or failed.
     */
    boolean exportBatchOperationItemsOnCreation,
    HistoryConfig history,
    InsertBatchingConfig insertBatchingConfig,
    InstantSource clock) {

  public static final int DEFAULT_QUEUE_SIZE = 1000;
  // Default memory limit: 20MB - aligned with CamundaExporter's default
  public static final int DEFAULT_QUEUE_MEMORY_LIMIT = 20;
  public static final int DEFAULT_MAX_VARCHAR_FIELD_LENGTH = 256;
  public static final int DEFAULT_BATCH_OPERATION_ITEM_INSERT_BLOCK_SIZE = 10000;
  public static final boolean DEFAULT_EXPORT_BATCH_OPERATION_ITEMS_ON_CREATION = true;

  public RdbmsWriterConfig {
    if (physicalTenantId == null || physicalTenantId.isBlank()) {
      throw new IllegalArgumentException(
          "physicalTenantId must not be null or blank, got: '" + physicalTenantId + "'");
    }
  }

  public static Builder builder() {
    return new Builder();
  }

  public static class Builder implements ObjectBuilder<RdbmsWriterConfig> {

    private int partitionId;
    private String physicalTenantId = PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
    private int queueSize = DEFAULT_QUEUE_SIZE;
    private int queueMemoryLimit = DEFAULT_QUEUE_MEMORY_LIMIT;
    private int batchOperationItemInsertBlockSize = DEFAULT_BATCH_OPERATION_ITEM_INSERT_BLOCK_SIZE;
    private boolean exportBatchOperationItemsOnCreation =
        DEFAULT_EXPORT_BATCH_OPERATION_ITEMS_ON_CREATION;
    private HistoryConfig history = new HistoryConfig.Builder().build();
    private InsertBatchingConfig insertBatchingConfig = new InsertBatchingConfig.Builder().build();
    private InstantSource clock = InstantSource.system();

    public Builder partitionId(final int partitionId) {
      this.partitionId = partitionId;
      return this;
    }

    public Builder physicalTenantId(final String physicalTenantId) {
      this.physicalTenantId = physicalTenantId;
      return this;
    }

    public Builder queueSize(final int queueSize) {
      this.queueSize = queueSize;
      return this;
    }

    public Builder queueMemoryLimit(final int queueMemoryLimit) {
      this.queueMemoryLimit = queueMemoryLimit;
      return this;
    }

    public Builder batchOperationItemInsertBlockSize(final int batchOperationItemInsertBlockSize) {
      this.batchOperationItemInsertBlockSize = batchOperationItemInsertBlockSize;
      return this;
    }

    public Builder exportBatchOperationItemsOnCreation(
        final boolean exportBatchOperationItemsOnCreation) {
      this.exportBatchOperationItemsOnCreation = exportBatchOperationItemsOnCreation;
      return this;
    }

    public Builder history(final HistoryConfig history) {
      this.history = history;
      return this;
    }

    public Builder insertBatchingConfig(final InsertBatchingConfig insertBatchingConfig) {
      this.insertBatchingConfig = insertBatchingConfig;
      return this;
    }

    public Builder clock(final InstantSource clock) {
      this.clock = clock;
      return this;
    }

    @Override
    public RdbmsWriterConfig build() {
      return new RdbmsWriterConfig(
          partitionId,
          physicalTenantId,
          queueSize,
          queueMemoryLimit,
          batchOperationItemInsertBlockSize,
          exportBatchOperationItemsOnCreation,
          history,
          insertBatchingConfig,
          clock);
    }
  }

  public record HistoryConfig(
      Duration defaultHistoryTTL,
      Duration decisionInstanceTTL,
      Duration defaultBatchOperationHistoryTTL,
      Duration batchOperationCancelProcessInstanceHistoryTTL,
      Duration batchOperationMigrateProcessInstanceHistoryTTL,
      Duration batchOperationModifyProcessInstanceHistoryTTL,
      Duration batchOperationResolveIncidentHistoryTTL,
      Duration minHistoryCleanupInterval,
      Duration maxHistoryCleanupInterval,
      int historyCleanupBatchSize,
      int historyCleanupProcessInstanceBatchSize,
      Duration usageMetricsCleanup,
      Duration usageMetricsTTL,
      Duration jobBatchMetricsCleanup,
      Duration jobBatchMetricsTTL,
      double maxHistoryCleanupUsage) {

    public static final Duration DEFAULT_HISTORY_TTL = Duration.ofDays(30);
    public static final Duration DEFAULT_BATCH_OPERATION_HISTORY_TTL = Duration.ofDays(5);
    public static final Duration DEFAULT_MIN_HISTORY_CLEANUP_INTERVAL = Duration.ofSeconds(5);
    public static final Duration DEFAULT_MAX_HISTORY_CLEANUP_INTERVAL = Duration.ofMinutes(60);
    public static final Duration DEFAULT_USAGE_METRICS_CLEANUP = Duration.ofDays(1);
    public static final Duration DEFAULT_USAGE_METRICS_TTL = Duration.ofDays(730);
    public static final Duration DEFAULT_JOB_METRICS_BATCH_CLEANUP_INTERVAL = Duration.ofDays(1);

    public static final int DEFAULT_HISTORY_CLEANUP_BATCH_SIZE = 10000;
    // Keep this smaller to avoid Oracle IN-clause limit (1000)
    // when passing PI keys to deleteRootProcessInstanceRelatedData()
    public static final int DEFAULT_HISTORY_CLEANUP_PROCESS_INSTANCE_BATCH_SIZE = 1000;

    /** Default maximum percentage usage of the exporter for history cleanup (25%). */
    public static final double DEFAULT_MAX_HISTORY_CLEANUP_USAGE = 0.25;

    public static HistoryConfig.Builder builder() {
      return new HistoryConfig.Builder();
    }

    public static class Builder implements ObjectBuilder<HistoryConfig> {

      private Duration defaultHistoryTTL = DEFAULT_HISTORY_TTL;
      private Duration decisionInstanceTTL = DEFAULT_HISTORY_TTL;
      private Duration defaultBatchOperationHistoryTTL = DEFAULT_BATCH_OPERATION_HISTORY_TTL;
      private Duration batchOperationCancelProcessInstanceHistoryTTL =
          DEFAULT_BATCH_OPERATION_HISTORY_TTL;
      private Duration batchOperationMigrateProcessInstanceHistoryTTL =
          DEFAULT_BATCH_OPERATION_HISTORY_TTL;
      private Duration batchOperationModifyProcessInstanceHistoryTTL =
          DEFAULT_BATCH_OPERATION_HISTORY_TTL;
      private Duration batchOperationResolveIncidentHistoryTTL =
          DEFAULT_BATCH_OPERATION_HISTORY_TTL;
      private Duration minHistoryCleanupInterval = DEFAULT_MIN_HISTORY_CLEANUP_INTERVAL;
      private Duration maxHistoryCleanupInterval = DEFAULT_MAX_HISTORY_CLEANUP_INTERVAL;
      private int historyCleanupBatchSize = DEFAULT_HISTORY_CLEANUP_BATCH_SIZE;
      private int historyCleanupProcessInstanceBatchSize =
          DEFAULT_HISTORY_CLEANUP_PROCESS_INSTANCE_BATCH_SIZE;
      private Duration usageMetricsCleanup = DEFAULT_USAGE_METRICS_CLEANUP;
      private Duration usageMetricsTTL = DEFAULT_USAGE_METRICS_TTL;
      private Duration jobBatchMetricsCleanupInterval = DEFAULT_JOB_METRICS_BATCH_CLEANUP_INTERVAL;
      private Duration jobBatchMetricsTTL = DEFAULT_HISTORY_TTL;
      private double maxHistoryCleanupUsage = DEFAULT_MAX_HISTORY_CLEANUP_USAGE;

      public HistoryConfig.Builder defaultHistoryTTL(final Duration defaultHistoryTTL) {
        this.defaultHistoryTTL = defaultHistoryTTL;
        return this;
      }

      public HistoryConfig.Builder decisionInstanceTTL(final Duration decisionInstanceTTL) {
        this.decisionInstanceTTL = decisionInstanceTTL;
        return this;
      }

      public HistoryConfig.Builder defaultBatchOperationHistoryTTL(
          final Duration defaultBatchOperationHistoryTTL) {
        this.defaultBatchOperationHistoryTTL = defaultBatchOperationHistoryTTL;
        return this;
      }

      public HistoryConfig.Builder batchOperationCancelProcessInstanceHistoryTTL(
          final Duration batchOperationCancelProcessInstanceHistoryTTL) {
        this.batchOperationCancelProcessInstanceHistoryTTL =
            batchOperationCancelProcessInstanceHistoryTTL;
        return this;
      }

      public HistoryConfig.Builder batchOperationMigrateProcessInstanceHistoryTTL(
          final Duration batchOperationMigrateProcessInstanceHistoryTTL) {
        this.batchOperationMigrateProcessInstanceHistoryTTL =
            batchOperationMigrateProcessInstanceHistoryTTL;
        return this;
      }

      public HistoryConfig.Builder batchOperationModifyProcessInstanceHistoryTTL(
          final Duration batchOperationModifyProcessInstanceHistoryTTL) {
        this.batchOperationModifyProcessInstanceHistoryTTL =
            batchOperationModifyProcessInstanceHistoryTTL;
        return this;
      }

      public HistoryConfig.Builder batchOperationResolveIncidentHistoryTTL(
          final Duration batchOperationResolveIncidentHistoryTTL) {
        this.batchOperationResolveIncidentHistoryTTL = batchOperationResolveIncidentHistoryTTL;
        return this;
      }

      public HistoryConfig.Builder minHistoryCleanupInterval(
          final Duration minHistoryCleanupInterval) {
        this.minHistoryCleanupInterval = minHistoryCleanupInterval;
        return this;
      }

      public HistoryConfig.Builder maxHistoryCleanupInterval(
          final Duration maxHistoryCleanupInterval) {
        this.maxHistoryCleanupInterval = maxHistoryCleanupInterval;
        return this;
      }

      public HistoryConfig.Builder historyCleanupBatchSize(final int historyCleanupBatchSize) {
        this.historyCleanupBatchSize = historyCleanupBatchSize;
        return this;
      }

      public HistoryConfig.Builder historyCleanupProcessInstanceBatchSize(
          final int historyCleanupProcessInstanceBatchSize) {
        this.historyCleanupProcessInstanceBatchSize = historyCleanupProcessInstanceBatchSize;
        return this;
      }

      public HistoryConfig.Builder usageMetricsCleanup(final Duration usageMetricsCleanup) {
        this.usageMetricsCleanup = usageMetricsCleanup;
        return this;
      }

      public HistoryConfig.Builder usageMetricsTTL(final Duration usageMetricsTTL) {
        this.usageMetricsTTL = usageMetricsTTL;
        return this;
      }

      public HistoryConfig.Builder jobBatchMetricsCleanupInterval(
          final Duration jobBatchMetricsCleanupInterval) {
        this.jobBatchMetricsCleanupInterval = jobBatchMetricsCleanupInterval;
        return this;
      }

      public HistoryConfig.Builder jobBatchMetricsTTL(final Duration jobBatchMetricsTTL) {
        this.jobBatchMetricsTTL = jobBatchMetricsTTL;
        return this;
      }

      public HistoryConfig.Builder maxHistoryCleanupUsage(final double maxHistoryCleanupUsage) {
        this.maxHistoryCleanupUsage = maxHistoryCleanupUsage;
        return this;
      }

      @Override
      public HistoryConfig build() {
        return new HistoryConfig(
            defaultHistoryTTL,
            decisionInstanceTTL,
            defaultBatchOperationHistoryTTL,
            batchOperationCancelProcessInstanceHistoryTTL,
            batchOperationMigrateProcessInstanceHistoryTTL,
            batchOperationModifyProcessInstanceHistoryTTL,
            batchOperationResolveIncidentHistoryTTL,
            minHistoryCleanupInterval,
            maxHistoryCleanupInterval,
            historyCleanupBatchSize,
            historyCleanupProcessInstanceBatchSize,
            usageMetricsCleanup,
            usageMetricsTTL,
            jobBatchMetricsCleanupInterval,
            jobBatchMetricsTTL,
            maxHistoryCleanupUsage);
      }
    }
  }

  public record HistoryDeletionConfig(
      Duration delayBetweenRuns,
      Duration maxDelayBetweenRuns,
      int queueBatchSize,
      int dependentRowLimit) {}

  public record InsertBatchingConfig(
      /*
       * The maximum size of variable insert batches.
       */
      int variableInsertBatchSize,
      /*
       * The maximum size of audit log and variable history insert batches.
       */
      int auditLogInsertBatchSize,
      /*
       * The maximum size of job insert batches.
       */
      int jobInsertBatchSize,
      /*
       * The maximum size of flow node instance insert batches.
       */
      int flowNodeInsertBatchSize) {

    public static final int DEFAULT_VARIABLE_INSERT_BATCH_SIZE = 25;
    // larger batch size for audit logs as they are written in larger volumes
    public static final int DEFAULT_AUDIT_LOG_INSERT_BATCH_SIZE = 50;
    public static final int DEFAULT_JOB_INSERT_BATCH_SIZE = 25;
    public static final int DEFAULT_FLOW_NODE_INSERT_BATCH_SIZE = 25;

    public static InsertBatchingConfig.Builder builder() {
      return new InsertBatchingConfig.Builder();
    }

    public static class Builder implements ObjectBuilder<InsertBatchingConfig> {

      private int variableInsertBatchSize = DEFAULT_VARIABLE_INSERT_BATCH_SIZE;
      private int auditLogInsertBatchSize = DEFAULT_AUDIT_LOG_INSERT_BATCH_SIZE;
      private int jobInsertBatchSize = DEFAULT_JOB_INSERT_BATCH_SIZE;
      private int flowNodeInsertBatchSize = DEFAULT_FLOW_NODE_INSERT_BATCH_SIZE;

      public Builder variableInsertBatchSize(final int variableInsertBatchSize) {
        this.variableInsertBatchSize = variableInsertBatchSize;
        return this;
      }

      public Builder auditLogInsertBatchSize(final int auditLogInsertBatchSize) {
        this.auditLogInsertBatchSize = auditLogInsertBatchSize;
        return this;
      }

      public Builder jobInsertBatchSize(final int jobInsertBatchSize) {
        this.jobInsertBatchSize = jobInsertBatchSize;
        return this;
      }

      public Builder flowNodeInsertBatchSize(final int flowNodeInsertBatchSize) {
        this.flowNodeInsertBatchSize = flowNodeInsertBatchSize;
        return this;
      }

      @Override
      public InsertBatchingConfig build() {
        return new InsertBatchingConfig(
            variableInsertBatchSize,
            auditLogInsertBatchSize,
            jobInsertBatchSize,
            flowNodeInsertBatchSize);
      }
    }
  }
}
