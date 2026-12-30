/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.service;

import io.camunda.db.rdbms.read.service.AuditLogDbReader;
import io.camunda.db.rdbms.read.service.ProcessInstanceDbReader;
import io.camunda.db.rdbms.write.RdbmsWriterConfig;
import io.camunda.db.rdbms.write.RdbmsWriterMetrics;
import io.camunda.db.rdbms.write.RdbmsWriters;
import io.camunda.search.entities.BatchOperationType;
import io.camunda.zeebe.util.VisibleForTesting;
import java.time.Duration;
import java.time.InstantSource;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntSupplier;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class HistoryCleanupService {

  private static final Logger LOG = LoggerFactory.getLogger(HistoryCleanupService.class);

  /** Oracle rejects an IN clause with more elements. */
  private static final int MAX_KEYS_PER_DELETE = 1000;

  private final Duration defaultHistoryTTL;
  private final Duration batchOperationCancelProcessInstanceHistoryTTL;
  private final Duration batchOperationMigrateProcessInstanceHistoryTTL;
  private final Duration batchOperationModifyProcessInstanceHistoryTTL;
  private final Duration batchOperationResolveIncidentHistoryTTL;
  private final Duration defaultBatchOperationHistoryTTL;
  private final Duration minCleanupInterval;
  private final Duration maxCleanupInterval;
  private final int cleanupBatchSize;
  private final int processInstanceBatchSize;
  private final Duration usageMetricsCleanup;
  private final Duration usageMetricsTTL;
  private final Duration jobBatchMetricsCleanup;
  private final Duration jobBatchMetricsTTL;
  private final double maxHistoryCleanupUsage;

  private final RdbmsWriterMetrics metrics;

  private final ProcessInstanceWriter processInstanceWriter;
  private final ProcessInstanceDbReader processInstanceReader;
  private final DecisionInstanceWriter decisionInstanceWriter;
  private final BatchOperationWriter batchOperationWriter;
  private final UsageMetricWriter usageMetricWriter;
  private final UsageMetricTUWriter usageMetricTUWriter;
  private final JobMetricsBatchWriter jobMetricsBatchWriter;
  private final AuditLogWriter auditLogWriter;
  private final AuditLogDbReader auditLogReader;
  private final InstantSource clock;
  private final Map<String, ProcessInstanceDependant> rootProcessInstanceDependentChildWriters;

  private final Map<Integer, Duration> lastCleanupInterval = new HashMap<>();

  public HistoryCleanupService(
      final RdbmsWriterConfig config,
      final RdbmsWriters rdbmsWriters,
      final ProcessInstanceDbReader processInstanceReader,
      final AuditLogDbReader auditLogReader) {
    LOG.info(
        "Creating HistoryCleanupService with default history ttl {}",
        config.history().defaultHistoryTTL());

    defaultHistoryTTL = config.history().defaultHistoryTTL();
    batchOperationCancelProcessInstanceHistoryTTL =
        config.history().batchOperationCancelProcessInstanceHistoryTTL();
    batchOperationMigrateProcessInstanceHistoryTTL =
        config.history().batchOperationMigrateProcessInstanceHistoryTTL();
    batchOperationModifyProcessInstanceHistoryTTL =
        config.history().batchOperationModifyProcessInstanceHistoryTTL();
    batchOperationResolveIncidentHistoryTTL =
        config.history().batchOperationResolveIncidentHistoryTTL();
    defaultBatchOperationHistoryTTL = config.history().defaultBatchOperationHistoryTTL();
    minCleanupInterval = config.history().minHistoryCleanupInterval();
    maxCleanupInterval = config.history().maxHistoryCleanupInterval();
    usageMetricsCleanup = config.history().usageMetricsCleanup();
    usageMetricsTTL = config.history().usageMetricsTTL();
    jobBatchMetricsCleanup = config.history().jobBatchMetricsCleanup();
    jobBatchMetricsTTL = config.history().jobBatchMetricsTTL();
    cleanupBatchSize = config.history().historyCleanupBatchSize();
    processInstanceBatchSize = config.history().historyCleanupProcessInstanceBatchSize();
    maxHistoryCleanupUsage = config.history().maxHistoryCleanupUsage();
    processInstanceWriter = rdbmsWriters.getProcessInstanceWriter();
    this.processInstanceReader = processInstanceReader;
    this.auditLogReader = auditLogReader;
    clock = config.clock();
    metrics = rdbmsWriters.getMetrics();
    decisionInstanceWriter = rdbmsWriters.getDecisionInstanceWriter();
    batchOperationWriter = rdbmsWriters.getBatchOperationWriter();
    usageMetricWriter = rdbmsWriters.getUsageMetricWriter();
    usageMetricTUWriter = rdbmsWriters.getUsageMetricTUWriter();
    jobMetricsBatchWriter = rdbmsWriters.getJobMetricsBatchWriter();
    auditLogWriter = rdbmsWriters.getAuditLogWriter();

    rootProcessInstanceDependentChildWriters =
        Map.ofEntries(
            Map.entry("flowNodeInstance", rdbmsWriters.getFlowNodeInstanceWriter()),
            Map.entry("incident", rdbmsWriters.getIncidentWriter()),
            Map.entry("userTask", rdbmsWriters.getUserTaskWriter()),
            Map.entry("variable", rdbmsWriters.getVariableWriter()),
            Map.entry("variableHistory", rdbmsWriters.getVariableHistoryWriter()),
            Map.entry("decisionInstance", rdbmsWriters.getDecisionInstanceWriter()),
            Map.entry("job", rdbmsWriters.getJobWriter()),
            Map.entry("sequenceFlow", rdbmsWriters.getSequenceFlowWriter()),
            Map.entry("messageSubscription", rdbmsWriters.getMessageSubscriptionWriter()),
            Map.entry(
                "correlatedMessageSubscription",
                rdbmsWriters.getCorrelatedMessageSubscriptionWriter()),
            Map.entry("auditLog", rdbmsWriters.getAuditLogWriter()),
            Map.entry("waitState", rdbmsWriters.getWaitStateWriter()),
            Map.entry("agentInstance", rdbmsWriters.getAgentInstanceWriter()),
            Map.entry("agentHistory", rdbmsWriters.getAgentHistoryWriter()),
            Map.entry("case", rdbmsWriters.getCaseWriter()));
  }

  public void scheduleProcessForHistoryCleanup(
      final Long processInstanceKey, final OffsetDateTime endDate) {
    final OffsetDateTime historyCleanupDate = endDate.plus(defaultHistoryTTL);

    LOG.trace(
        "Scheduling process instance cleanup for key {} at {}",
        processInstanceKey,
        historyCleanupDate);
    // Only update the process instance record itself (single row update) if it is a root process
    // instance
    // Child entities will be deleted by the cleanup job using the PI's cleanup date
    processInstanceWriter.scheduleForHistoryCleanup(processInstanceKey, historyCleanupDate);
  }

  /**
   * Sets the cleanup date of a batch operation, but not of its audit log entries. The history
   * cleanup deletes those once the batch operation is gone, see {@link
   * #deleteOrphanedBatchOperationAuditLogs}.
   */
  public void scheduleBatchOperationForHistoryCleanup(
      final String batchOperationKey,
      final BatchOperationType batchOperationType,
      final OffsetDateTime endDate) {

    final var ttl = resolveBatchOperationTTL(batchOperationType);
    final var historyCleanupDate = endDate.plus(ttl);

    LOG.trace(
        "Scheduling batch operation cleanup for key {} at {}",
        batchOperationKey,
        historyCleanupDate);
    batchOperationWriter.scheduleForHistoryCleanup(batchOperationKey, historyCleanupDate);
  }

  /**
   * Returns the cleanup date with which a partition other than the lead inserts a batch operation.
   * If the partition is behind by more than the retention, the lead may already have deleted the
   * batch operation. The insert then recreates it, and no later record is sure to date it, so it
   * gets a full retention from now. If the creation itself reached the partition late, its date is
   * too recent to tell; {@link #scheduleBatchOperationForHistoryCleanupIfUnset} covers a cancel.
   *
   * @return the cleanup date, or null if the batch operation cannot have been deleted yet
   */
  public @Nullable OffsetDateTime cleanupDateForLateBatchOperation(
      final BatchOperationType batchOperationType, final OffsetDateTime creationDate) {
    final var ttl = resolveBatchOperationTTL(batchOperationType);
    final var now = clock.instant().atOffset(ZoneOffset.UTC);
    return creationDate.plus(ttl).isAfter(now) ? null : now.plus(ttl);
  }

  /**
   * Like {@link #scheduleBatchOperationForHistoryCleanup}, but keeps a date the batch operation
   * already has. Partitions other than the lead use it for a cancel, because the lead does not wait
   * for them: it may have deleted the batch operation before they received its creation.
   */
  public void scheduleBatchOperationForHistoryCleanupIfUnset(
      final String batchOperationKey,
      final BatchOperationType batchOperationType,
      final OffsetDateTime endDate) {
    batchOperationWriter.scheduleForHistoryCleanupIfUnset(
        batchOperationKey, endDate.plus(resolveBatchOperationTTL(batchOperationType)));
  }

  private Duration maxBatchOperationHistoryTTL() {
    return Stream.of(
            defaultBatchOperationHistoryTTL,
            batchOperationCancelProcessInstanceHistoryTTL,
            batchOperationMigrateProcessInstanceHistoryTTL,
            batchOperationModifyProcessInstanceHistoryTTL,
            batchOperationResolveIncidentHistoryTTL)
        .max(Duration::compareTo)
        .orElseThrow();
  }

  @VisibleForTesting
  public Duration resolveBatchOperationTTL(final BatchOperationType type) {
    return switch (type) {
      case CANCEL_PROCESS_INSTANCE -> batchOperationCancelProcessInstanceHistoryTTL;
      case MIGRATE_PROCESS_INSTANCE -> batchOperationMigrateProcessInstanceHistoryTTL;
      case MODIFY_PROCESS_INSTANCE -> batchOperationModifyProcessInstanceHistoryTTL;
      case RESOLVE_INCIDENT -> batchOperationResolveIncidentHistoryTTL;
      default -> defaultBatchOperationHistoryTTL;
    };
  }

  public Duration cleanupHistory(final int partitionId, final OffsetDateTime cleanupDate) {
    LOG.trace("Cleanup history for partition {} with TTL before {}", partitionId, cleanupDate);

    try (final var sample = metrics.measureHistoryCleanupDuration()) {
      final long start = System.currentTimeMillis();

      final var numDeletedRecords = new HashMap<String, Integer>();

      // Query expired process instances (bounded by processInstanceBatchSize)
      // This is kept small to avoid Oracle IN-clause limit (1000) when passing
      // PI keys to deleteRootProcessInstanceRelatedData()
      final List<Long> expiredRootProcessInstanceKeys =
          processInstanceReader.selectExpiredRootProcessInstances(
              partitionId, cleanupDate, processInstanceBatchSize);

      if (!expiredRootProcessInstanceKeys.isEmpty()) {
        LOG.debug(
            "Found {} expired root process instances for cleanup on partition {}",
            expiredRootProcessInstanceKeys.size(),
            partitionId);

        // Delete the child entities of all expired PIs in cleanupBatchSize-sized statements.
        // Each statement commits on its own, so chunking bounds the locks and WAL a single delete
        // takes while still clearing the whole batch within this cleanup cycle.
        int totalChildEntitiesDeleted = 0;
        for (final var entry : rootProcessInstanceDependentChildWriters.entrySet()) {
          final var writer = entry.getValue();
          final var numDeleted =
              deleteInBatches(
                  () ->
                      writer.deleteRootProcessInstanceRelatedData(
                          expiredRootProcessInstanceKeys, cleanupBatchSize));
          totalChildEntitiesDeleted += numDeleted;
          numDeletedRecords.put(entry.getKey(), numDeleted);
        }

        final int deletedChildPIs =
            deleteInBatches(
                () ->
                    processInstanceWriter.deleteChildrenByRootProcessInstances(
                        expiredRootProcessInstanceKeys, cleanupBatchSize));
        totalChildEntitiesDeleted += deletedChildPIs;
        numDeletedRecords.put("childProcessInstance", deletedChildPIs);
        LOG.debug(
            "Deleted {} child process instances with no remaining dependents on partition {}",
            deletedChildPIs,
            partitionId);

        // All dependents of the expired root process instances are gone now, so they can follow
        final int deletedRPIs = processInstanceWriter.deleteByKeys(expiredRootProcessInstanceKeys);
        numDeletedRecords.put("rootProcessInstance", deletedRPIs);
        LOG.debug(
            "Deleted {} root process instances and {} of their child entities on partition {}",
            deletedRPIs,
            totalChildEntitiesDeleted,
            partitionId);
      }

      // Keep existing logic for batch operations (no change needed)
      numDeletedRecords.put(
          "batchOperation", batchOperationWriter.cleanupHistory(cleanupDate, cleanupBatchSize));

      // Batch operation audit logs have no cleanup date and go after their batch operation. The age
      // limit keeps them for the retention even if this partition exports them late.
      numDeletedRecords.put(
          "batchOperationAuditLog",
          deleteOrphanedBatchOperationAuditLogs(
              partitionId, cleanupDate.minus(maxBatchOperationHistoryTTL()), cleanupBatchSize));

      // Clean up standalone decision instances (without process instance context)
      numDeletedRecords.put(
          "standaloneDecisionInstance",
          decisionInstanceWriter.cleanupHistory(partitionId, cleanupDate, cleanupBatchSize));

      // Clean up audit logs for standalone decision instances
      numDeletedRecords.put(
          "standaloneDecisionAuditLog",
          auditLogWriter.cleanupHistory(partitionId, cleanupDate, cleanupBatchSize));

      final long end = System.currentTimeMillis();
      logCleanUpInfo("", partitionId, numDeletedRecords, cleanupDate, end, start);

      final var nextDuration =
          calculateNewDuration(
              lastCleanupInterval.get(partitionId),
              numDeletedRecords,
              Duration.ofMillis(end - start));
      LOG.trace("Schedule next cleanup for partition {} with TTL in {}", partitionId, nextDuration);

      saveLastCleanupInterval(partitionId, nextDuration);
      return nextDuration;
    }
  }

  public Duration cleanupUsageMetricsHistory(final int partitionId, final OffsetDateTime now) {

    final var cleanupDate = now.minus(usageMetricsTTL);
    LOG.trace(
        "Cleanup usage metrics history for partition {} with date before {}",
        partitionId,
        cleanupDate);

    try (final var sample = metrics.measureUsageMetricsHistoryCleanupDuration()) {
      final long start = System.currentTimeMillis();

      final var numDeletedRecords = new HashMap<String, Integer>();
      numDeletedRecords.put(
          "usageMetrics",
          usageMetricWriter.cleanupMetrics(partitionId, cleanupDate, cleanupBatchSize));
      numDeletedRecords.put(
          "usageMetricsTU",
          usageMetricTUWriter.cleanupMetrics(partitionId, cleanupDate, cleanupBatchSize));

      final long end = System.currentTimeMillis();

      logCleanUpInfo("Usage Metrics", partitionId, numDeletedRecords, cleanupDate, end, start);
    }

    return usageMetricsCleanup;
  }

  public Duration cleanupJobBatchMetricsHistory(final int partitionId, final OffsetDateTime now) {

    final var cleanupDate = now.minus(jobBatchMetricsTTL);
    LOG.trace(
        "Cleanup job batch metrics history for partition {} with date before {}",
        partitionId,
        cleanupDate);

    try (final var sample = metrics.measureJobBatchMetricsHistoryCleanupDuration()) {
      final long start = System.currentTimeMillis();

      final var numDeletedRecords = new HashMap<String, Integer>();
      numDeletedRecords.put(
          "jobBatchMetrics",
          jobMetricsBatchWriter.cleanupMetrics(partitionId, cleanupDate, cleanupBatchSize));

      final long end = System.currentTimeMillis();

      logCleanUpInfo("Job Batch Metrics", partitionId, numDeletedRecords, cleanupDate, end, start);
    }

    return jobBatchMetricsCleanup;
  }

  /**
   * Repeats {@code delete} until it removes fewer rows than {@code cleanupBatchSize}, which is the
   * point at which nothing it targets is left. Keeping the limit on each individual statement
   * bounds how many rows a single delete locks, without bounding the cleanup cycle itself.
   */
  private int deleteInBatches(final IntSupplier delete) {
    int totalDeleted = 0;
    int numDeleted;
    do {
      numDeleted = delete.getAsInt();
      totalDeleted += numDeleted;
    } while (numDeleted >= cleanupBatchSize);
    return totalDeleted;
  }

  /**
   * Deletes batch operation entries of this partition that are older than {@code createdBefore} and
   * whose batch operation no longer exists. Exporters give these entries no cleanup date: every
   * partition that exports a cancel would update the same entries, and flushes that do so in a
   * different order deadlock (#72027).
   *
   * @return the number of deleted entries, at most {@code limit}
   */
  @VisibleForTesting
  public int deleteOrphanedBatchOperationAuditLogs(
      final int partitionId, final OffsetDateTime createdBefore, final int limit) {
    int totalDeleted = 0;
    while (totalDeleted < limit) {
      final int chunkSize = Math.min(limit - totalDeleted, MAX_KEYS_PER_DELETE);
      final var auditLogKeys =
          auditLogReader.selectOrphanedBatchOperationAuditLogKeys(
              partitionId, createdBefore, chunkSize);
      if (!auditLogKeys.isEmpty()) {
        totalDeleted += auditLogWriter.deleteByKeys(auditLogKeys);
      }
      if (auditLogKeys.size() < chunkSize) {
        break;
      }
    }
    return totalDeleted;
  }

  private void logCleanUpInfo(
      final String cleanupType,
      final int partitionId,
      final HashMap<String, Integer> numDeletedRecords,
      final OffsetDateTime cleanupDate,
      final long end,
      final long start) {
    final int sum = numDeletedRecords.values().stream().mapToInt(Integer::intValue).sum();

    LOG.debug("Deleted {}history records: {}", cleanupType, numDeletedRecords);
    for (final var entry : numDeletedRecords.entrySet()) {
      LOG.debug("    Deleted {}s: {}", entry.getKey(), entry.getValue());
      metrics.recordHistoryCleanupEntities(entry.getValue(), entry.getKey());
    }

    LOG.debug(
        "{}Cleanup history for partition {} with TTL before {} took {} ms. Deleted {} records",
        cleanupType,
        partitionId,
        cleanupDate,
        end - start,
        sum);
  }

  private void saveLastCleanupInterval(final int partitionId, final Duration nextDuration) {
    if (lastCleanupInterval.put(partitionId, nextDuration) == null) {
      metrics.registerCleanupBackoffDurationGauge(
          () -> lastCleanupInterval.get(partitionId).toMillis());
    }
  }

  /**
   * Calculates the next cleanup interval duration based on the number of deleted records, the
   * previous interval, and the actual cleanup duration. The interval is adjusted as follows:
   *
   * <ul>
   *   <li>If this is the first run ({@code lastDuration} is {@code null}), use {@code
   *       minCleanupInterval}.
   *   <li>If deleted root process instances are fewer than half of {@code processInstanceBatchSize}
   *       AND other entities (standalone decisions, audit logs, batch operations) are fewer than
   *       half of {@code cleanupBatchSize}, double the interval, but do not exceed {@code
   *       maxCleanupInterval}.
   *   <li>If deleted root process instances hit or exceed {@code processInstanceBatchSize} OR any
   *       other entity type hits or exceeds {@code cleanupBatchSize}, halve the interval, but do
   *       not go below {@code minCleanupInterval}.
   *   <li>Otherwise, keep the interval unchanged.
   *   <li>Additionally, if {@code cleanupDuration} is provided, enforce that the cleanup duration
   *       does not exceed {@code maxHistoryCleanupUsage} of the total cycle time (cleanup +
   *       interval). The required interval is {@code cleanupDuration * (1 - maxUsage) / maxUsage}.
   *       The final interval is the maximum of the batch-size-based result and this required
   *       interval, capped at {@code maxCleanupInterval}.
   * </ul>
   *
   * @param lastDuration the previous cleanup interval duration, or {@code null} if first run
   * @param numDeletedRecords a map containing the number of deleted records by entity type
   * @param cleanupDuration the actual time taken by the last cleanup run
   * @return the next cleanup interval duration
   */
  @VisibleForTesting
  Duration calculateNewDuration(
      final Duration lastDuration,
      final Map<String, Integer> numDeletedRecords,
      final Duration cleanupDuration) {
    final int deletedProcessInstances = numDeletedRecords.getOrDefault("rootProcessInstance", 0);

    // Check if process instances hit their batch size limit
    final boolean processInstancesHitLimit = deletedProcessInstances >= processInstanceBatchSize;

    // Check if any other entity type hit the cleanup batch size limit
    final int maxOtherEntityDeleted =
        numDeletedRecords.values().stream().mapToInt(Integer::intValue).max().orElse(0);
    final boolean otherEntitiesHitLimit = maxOtherEntityDeleted >= cleanupBatchSize;

    Duration nextDuration;

    if (lastDuration == null) {
      nextDuration = minCleanupInterval;
    } else if (deletedProcessInstances < processInstanceBatchSize / 2
        && maxOtherEntityDeleted < cleanupBatchSize / 2) {
      // Both process instances and other entities are below half their respective thresholds
      nextDuration = lastDuration.multipliedBy(2);
      nextDuration =
          nextDuration.compareTo(maxCleanupInterval) < 0 ? nextDuration : maxCleanupInterval;
    } else if (processInstancesHitLimit || otherEntitiesHitLimit) {
      // Either process instances or other entities hit their respective limits
      nextDuration = lastDuration.dividedBy(2);
      nextDuration =
          nextDuration.compareTo(minCleanupInterval) > 0 ? nextDuration : minCleanupInterval;
    } else {
      nextDuration = lastDuration;
    }

    return ensureWithinMaxHistoryCleanupUsage(nextDuration, cleanupDuration);
  }

  /**
   * Enforces the {@code maxHistoryCleanupUsage} limit. If the actual cleanup duration would cause
   * the cleanup to exceed the configured maximum percentage of total cycle time (cleanup +
   * interval), the interval is increased so that the ratio is respected.
   *
   * <p>Required interval = {@code lastCleanupDuration / maxUsage} - lastCleanupDuration, capped at
   * {@code maxCleanupInterval}.
   *
   * @param proposedDuration the interval proposed by the batch-size-based logic
   * @param lastCleanupDuration the actual time taken by the last cleanup run, or {@code null} if
   *     unknown
   * @return the interval to use, which is at least {@code proposedDuration}
   */
  @VisibleForTesting
  Duration ensureWithinMaxHistoryCleanupUsage(
      final Duration proposedDuration, final Duration lastCleanupDuration) {
    if (lastCleanupDuration == null
        || lastCleanupDuration.isZero()
        || maxHistoryCleanupUsage <= 0) {
      return proposedDuration;
    }

    final var usageLimitedMs =
        (long)
            (lastCleanupDuration.toMillis() * (1.0 / maxHistoryCleanupUsage)
                - lastCleanupDuration.toMillis());
    final var usageLimitedInterval = Duration.ofMillis(usageLimitedMs);

    if (usageLimitedInterval.compareTo(proposedDuration) > 0) {
      LOG.debug(
          "Usage limit enforced: cleanup took {}ms, maxUsage={}%, required interval={}ms (was {}ms)",
          lastCleanupDuration.toMillis(),
          maxHistoryCleanupUsage * 100,
          usageLimitedMs,
          proposedDuration.toMillis());
      return usageLimitedInterval.compareTo(maxCleanupInterval) < 0
          ? usageLimitedInterval
          : maxCleanupInterval;
    }

    return proposedDuration;
  }

  @VisibleForTesting
  public Duration getHistoryCleanupInterval() {
    return defaultHistoryTTL;
  }

  public Duration getCurrentCleanupInterval(final int partitionId) {
    return lastCleanupInterval.getOrDefault(partitionId, minCleanupInterval);
  }

  public Duration getUsageMetricsHistoryCleanupInterval() {
    return usageMetricsCleanup;
  }

  public Duration getJobBatchMetricsHistoryCleanupInterval() {
    return jobBatchMetricsCleanup;
  }
}
