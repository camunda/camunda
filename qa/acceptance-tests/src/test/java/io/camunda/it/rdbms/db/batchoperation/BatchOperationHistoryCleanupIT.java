/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.batchoperation;

import static org.assertj.core.api.AssertionsForClassTypes.assertThat;

import io.camunda.db.rdbms.write.RdbmsWriterConfig;
import io.camunda.db.rdbms.write.RdbmsWriterConfig.HistoryConfig;
import io.camunda.db.rdbms.write.service.HistoryCleanupService;
import io.camunda.it.rdbms.db.fixtures.AuditLogFixtures;
import io.camunda.it.rdbms.db.fixtures.BatchOperationFixtures;
import io.camunda.it.rdbms.db.fixtures.CommonFixtures;
import io.camunda.it.rdbms.db.util.CamundaRdbmsInvocationContextProviderExtension;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.search.entities.AuditLogEntity.AuditLogEntityType;
import io.camunda.search.entities.BatchOperationType;
import io.camunda.search.query.BatchOperationItemQuery;
import io.camunda.security.core.authz.ResourceAccessChecks;
import java.time.OffsetDateTime;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

@Tag("rdbms")
@ExtendWith(CamundaRdbmsInvocationContextProviderExtension.class)
public class BatchOperationHistoryCleanupIT {

  @TestTemplate
  public void shouldCleanupBatchOperations(final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        new HistoryCleanupService(config, rdbmsWriter, rdbmsService.getProcessInstanceReader());
    final var batchOperationReader = rdbmsService.getBatchOperationReader();
    final var batchOperationItemReader = rdbmsService.getBatchOperationItemReader();
    final var auditLogReader = rdbmsService.getAuditLogReader();

    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final BatchOperationType batchOperationType = batchOperation.operationType();
    final var auditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter, b -> b.entityKey(batchOperationKey).entityType(AuditLogEntityType.BATCH));

    BatchOperationFixtures.createAndSaveRandomBatchOperationItems(
        rdbmsWriter, batchOperationKey, 5);

    // AND we schedule history cleanup
    final OffsetDateTime now = OffsetDateTime.now();
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        batchOperationKey, batchOperationType, now);
    rdbmsWriter.flush();

    // WHEN we do the history cleanup (partition doesn't matter here)
    final OffsetDateTime cleanupDate =
        now.plus(RdbmsWriterConfig.HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL)
            .plusSeconds(1);
    historyCleanupService.cleanupHistory(0, cleanupDate);

    // THEN
    assertThat(batchOperationReader.findOne(batchOperationKey)).isEmpty();
    final var query =
        BatchOperationItemQuery.of(b -> b.filter(f -> f.batchOperationKeys(batchOperationKey)));
    assertThat(batchOperationItemReader.search(query).total()).isEqualTo(0);
    assertThat(auditLogReader.getById(auditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNull();
  }

  @TestTemplate
  public void shouldCleanupBatchOperationAuditLogsInsertedAfterScheduling(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    // Partition 1 writes the audit log entries of a batch operation, but the lead partition sets
    // their cleanup dates when the batch operation ends. When partition 1's exporter is behind,
    // it inserts entries after that, without a cleanup date.
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        new HistoryCleanupService(config, rdbmsWriter, rdbmsService.getProcessInstanceReader());
    final var auditLogReader = rdbmsService.getAuditLogReader();

    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final OffsetDateTime now = OffsetDateTime.now();
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        batchOperationKey, batchOperation.operationType(), now);
    rdbmsWriter.flush();

    final var lateAuditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(batchOperationKey).entityType(AuditLogEntityType.BATCH).partitionId(0));
    // AND an entry of the same batch operation written on another partition
    final var otherPartitionAuditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(batchOperationKey).entityType(AuditLogEntityType.BATCH).partitionId(1));
    // AND an entry of a batch operation that has not ended
    final var runningBatchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var runningAuditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(runningBatchOperation.batchOperationKey())
                    .entityType(AuditLogEntityType.BATCH)
                    .partitionId(0));

    // WHEN we do the history cleanup of partition 0 after the batch operation expired
    final OffsetDateTime cleanupDate =
        now.plus(RdbmsWriterConfig.HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL)
            .plusSeconds(1);
    historyCleanupService.cleanupHistory(0, cleanupDate);

    // THEN
    assertThat(auditLogReader.getById(lateAuditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNull();
    assertThat(
            auditLogReader.getById(
                otherPartitionAuditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNotNull();
    assertThat(
            auditLogReader.getById(runningAuditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNotNull();
  }

  @TestTemplate
  public void shouldKeepBatchOperationUntilOtherPartitionReconcilesItsAuditLogs(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    // Partition 1 writes the audit log entries of a batch operation, and its history cleanup sets
    // their dates. When partition 0 cleans up first, the batch operation must survive until
    // partition 1 has set those dates, or the entries stay undated forever (#72027).
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        new HistoryCleanupService(config, rdbmsWriter, rdbmsService.getProcessInstanceReader());
    final var batchOperationReader = rdbmsService.getBatchOperationReader();
    final var auditLogReader = rdbmsService.getAuditLogReader();

    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final OffsetDateTime now = OffsetDateTime.now();
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        batchOperationKey, batchOperation.operationType(), now);
    rdbmsWriter.flush();

    // AND an audit log entry of partition 1 that is still undated
    final var partitionOneAuditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(batchOperationKey).entityType(AuditLogEntityType.BATCH).partitionId(1));

    final OffsetDateTime cleanupDate =
        now.plus(RdbmsWriterConfig.HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL)
            .plusSeconds(1);

    // WHEN partition 0 cleans up before partition 1
    historyCleanupService.cleanupHistory(0, cleanupDate);

    // THEN the batch operation is kept, because the entry of partition 1 has no cleanup date
    assertThat(batchOperationReader.findOne(batchOperationKey)).isPresent();

    // WHEN partition 1 cleans up
    historyCleanupService.cleanupHistory(1, cleanupDate);

    // THEN its entry gets the cleanup date, and the batch operation is deleted
    assertThat(batchOperationReader.findOne(batchOperationKey)).isEmpty();
    assertThat(
            auditLogReader.getById(
                partitionOneAuditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNull();
  }

  @TestTemplate
  public void shouldDateAllLateBatchOperationAuditLogsWhenMoreThanCleanupBatchSize(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    // One cleanup dates at most one batch of late entries. The batch operation must outlive the
    // cleanup, so the next cleanup can still copy its date to the remaining entries.
    final var rdbmsService = testApplication.getRdbmsService();
    final var config =
        new RdbmsWriterConfig.Builder()
            .partitionId(0)
            .history(HistoryConfig.builder().historyCleanupBatchSize(1).build())
            .build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        new HistoryCleanupService(config, rdbmsWriter, rdbmsService.getProcessInstanceReader());
    final var batchOperationReader = rdbmsService.getBatchOperationReader();
    final var auditLogReader = rdbmsService.getAuditLogReader();
    final int partition = uniquePartitionId();

    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final OffsetDateTime now = OffsetDateTime.now();
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        batchOperationKey, batchOperation.operationType(), now);
    rdbmsWriter.flush();
    final var firstLateAuditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(batchOperationKey)
                    .entityType(AuditLogEntityType.BATCH)
                    .partitionId(partition));
    final var secondLateAuditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(batchOperationKey)
                    .entityType(AuditLogEntityType.BATCH)
                    .partitionId(partition));
    final OffsetDateTime cleanupDate =
        now.plus(HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL).plusSeconds(1);

    // WHEN the first cleanup dates only one of the entries
    historyCleanupService.cleanupHistory(partition, cleanupDate);

    // THEN the batch operation is kept for the other entry
    assertThat(batchOperationReader.findOne(batchOperationKey)).isPresent();

    // WHEN the next cleanup runs
    historyCleanupService.cleanupHistory(partition, cleanupDate);

    // THEN both entries were dated and deleted
    assertThat(
            auditLogReader.getById(
                firstLateAuditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNull();
    assertThat(
            auditLogReader.getById(
                secondLateAuditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNull();
  }

  @TestTemplate
  public void shouldCleanupBatchOperationAuditLogsInsertedAfterTheBatchOperationWasDeleted(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    // When partition 1's exporter is behind by more than the batch operation retention, the
    // batch operation is deleted before partition 1 inserts its cancellation entry, so the history
    // cleanup has no date to copy to the entry.
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        new HistoryCleanupService(config, rdbmsWriter, rdbmsService.getProcessInstanceReader());
    final var batchOperationReader = rdbmsService.getBatchOperationReader();
    final var auditLogReader = rdbmsService.getAuditLogReader();
    final int partition = uniquePartitionId();

    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final OffsetDateTime endDate = OffsetDateTime.now();
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        batchOperationKey, batchOperation.operationType(), endDate);
    rdbmsWriter.flush();
    final OffsetDateTime cleanupDate =
        endDate.plus(HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL).plusSeconds(1);
    historyCleanupService.cleanupHistory(partition, cleanupDate);
    assertThat(batchOperationReader.findOne(batchOperationKey)).isEmpty();

    // AND partition 1 inserts the cancellation entry, written when the batch operation ended
    final var lateAuditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(batchOperationKey)
                    .entityType(AuditLogEntityType.BATCH)
                    .partitionId(partition)
                    .timestamp(endDate));
    // AND an entry of a batch operation the lead partition has not exported yet
    final var recentAuditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(String.valueOf(CommonFixtures.nextKey()))
                    .entityType(AuditLogEntityType.BATCH)
                    .partitionId(partition)
                    .timestamp(cleanupDate));

    // WHEN two more cleanups run: the first dates the entry, the next deletes it
    historyCleanupService.cleanupHistory(partition, cleanupDate);
    historyCleanupService.cleanupHistory(partition, cleanupDate.plusSeconds(1));

    // THEN
    assertThat(auditLogReader.getById(lateAuditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNull();
    assertThat(
            auditLogReader.getById(recentAuditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNotNull();
  }

  @TestTemplate
  public void shouldCleanupBatchOperationRecreatedAfterItWasDeleted(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    // A partition behind by more than the batch operation retention exports the creation after the
    // lead deleted the batch operation, which recreates it without a cleanup date. Its cancel then
    // dates the recreated batch operation, and the cleanup dates the entries from it.
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        new HistoryCleanupService(config, rdbmsWriter, rdbmsService.getProcessInstanceReader());
    final var batchOperationReader = rdbmsService.getBatchOperationReader();
    final var auditLogReader = rdbmsService.getAuditLogReader();
    final int partition = uniquePartitionId();

    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final OffsetDateTime endDate = OffsetDateTime.now();
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        batchOperationKey, batchOperation.operationType(), endDate);
    rdbmsWriter.flush();
    final OffsetDateTime cleanupDate =
        endDate.plus(HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL).plusSeconds(1);
    historyCleanupService.cleanupHistory(partition, cleanupDate);
    assertThat(batchOperationReader.findOne(batchOperationKey)).isEmpty();

    BatchOperationFixtures.createAndSaveBatchOperation(
        rdbmsWriter,
        b -> b.batchOperationKey(batchOperationKey).operationType(batchOperation.operationType()));
    final var lateAuditLog =
        AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(batchOperationKey)
                    .entityType(AuditLogEntityType.BATCH)
                    .partitionId(partition)
                    .timestamp(endDate));

    // WHEN the partition exports its cancel, and its history cleanup runs
    historyCleanupService.scheduleBatchOperationForHistoryCleanupIfUnset(
        batchOperationKey, batchOperation.operationType(), endDate);
    rdbmsWriter.flush();
    historyCleanupService.cleanupHistory(partition, cleanupDate);

    // THEN
    assertThat(batchOperationReader.findOne(batchOperationKey)).isEmpty();
    assertThat(auditLogReader.getById(lateAuditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNull();
  }

  @TestTemplate
  public void shouldKeepTheLeadsCleanupDateWhenAnotherPartitionDatesTheBatchOperation(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        new HistoryCleanupService(config, rdbmsWriter, rdbmsService.getProcessInstanceReader());
    final var batchOperationReader = rdbmsService.getBatchOperationReader();

    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final OffsetDateTime endDate = OffsetDateTime.now();
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        batchOperationKey, batchOperation.operationType(), endDate);
    rdbmsWriter.flush();

    // WHEN another partition exports its cancel later
    historyCleanupService.scheduleBatchOperationForHistoryCleanupIfUnset(
        batchOperationKey, batchOperation.operationType(), endDate.plusDays(10));
    rdbmsWriter.flush();
    historyCleanupService.cleanupHistory(
        uniquePartitionId(),
        endDate.plus(HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL).plusSeconds(1));

    // THEN the batch operation expired at the lead's date
    assertThat(batchOperationReader.findOne(batchOperationKey)).isEmpty();
  }

  @TestTemplate
  public void shouldNOTCleanupBatchOperations(final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        new HistoryCleanupService(config, rdbmsWriter, rdbmsService.getProcessInstanceReader());
    final var batchOperationReader = rdbmsService.getBatchOperationReader();
    final var batchOperationItemReader = rdbmsService.getBatchOperationItemReader();
    final var auditLogReader = rdbmsService.getAuditLogReader();

    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final BatchOperationType batchOperationType = batchOperation.operationType();
    final var auditLog =
        AuditLogFixtures.createAndSaveAuditLog(rdbmsWriter, b -> b.entityKey(batchOperationKey));
    final var entityKey = auditLog.entityKey();

    BatchOperationFixtures.createAndSaveRandomBatchOperationItems(
        rdbmsWriter, batchOperationKey, 5);

    // AND we schedule history cleanup
    final OffsetDateTime now = OffsetDateTime.now();
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        batchOperationKey, batchOperationType, now);
    rdbmsWriter.flush();

    // WHEN we do the history cleanup too early (partition doesn't matter here)
    historyCleanupService.cleanupHistory(0, now);

    // THEN
    assertThat(batchOperationReader.findOne(batchOperationKey)).isPresent();
    final var query =
        BatchOperationItemQuery.of(b -> b.filter(f -> f.batchOperationKeys(batchOperationKey)));
    assertThat(batchOperationItemReader.search(query).total()).isEqualTo(5);
    assertThat(auditLogReader.getById(auditLog.auditLogKey(), ResourceAccessChecks.disabled()))
        .isNotNull();
  }

  /** Keeps the audit log entries of a test apart from those other tests write to the database. */
  private static int uniquePartitionId() {
    return ThreadLocalRandom.current().nextInt(1_000, 1_000_000);
  }
}
