/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.batchoperation;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static org.assertj.core.api.AssertionsForClassTypes.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatCode;

import io.camunda.db.rdbms.RdbmsService;
import io.camunda.db.rdbms.sql.BatchOperationMapper;
import io.camunda.db.rdbms.write.RdbmsMapperBundle;
import io.camunda.db.rdbms.write.RdbmsWriterConfig;
import io.camunda.db.rdbms.write.RdbmsWriterConfig.HistoryConfig;
import io.camunda.db.rdbms.write.RdbmsWriters;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.ibatis.session.TransactionIsolationLevel;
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
        createHistoryCleanupService(rdbmsService, config, rdbmsWriter);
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
  public void shouldKeepBatchOperationAuditLogsUntilTheirBatchOperationIsDeleted(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN a running batch operation and its audit log, both older than the retention
    final var rdbmsService = testApplication.getRdbmsService();
    final int partition = uniquePartitionId();
    final var config = new RdbmsWriterConfig.Builder().partitionId(partition).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        createHistoryCleanupService(rdbmsService, config, rdbmsWriter);
    final var auditLogReader = rdbmsService.getAuditLogReader();
    final OffsetDateTime now = OffsetDateTime.now();
    final OffsetDateTime created =
        now.minus(HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL).minusDays(1);
    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final var auditLogKey = createBatchAuditLog(rdbmsWriter, batchOperationKey, partition, created);

    // WHEN
    historyCleanupService.cleanupHistory(partition, now);

    // THEN
    assertThat(auditLogReader.getById(auditLogKey, ResourceAccessChecks.disabled())).isNotNull();

    // WHEN the batch operation ends, and another partition deletes it after it expired
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        batchOperationKey, batchOperation.operationType(), now);
    rdbmsWriter.flush();
    final OffsetDateTime expired =
        now.plus(HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL).plusSeconds(1);
    historyCleanupService.cleanupHistory(uniquePartitionId(), expired);

    // THEN the audit log is left to the partition that wrote it
    assertThat(rdbmsService.getBatchOperationReader().findOne(batchOperationKey)).isEmpty();
    assertThat(auditLogReader.getById(auditLogKey, ResourceAccessChecks.disabled())).isNotNull();

    // WHEN
    historyCleanupService.cleanupHistory(partition, expired);

    // THEN
    assertThat(auditLogReader.getById(auditLogKey, ResourceAccessChecks.disabled())).isNull();
  }

  @TestTemplate
  public void shouldDeleteOnlyExpiredBatchAuditLogsWithoutBatchOperation(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN audit logs without a batch operation, as when partition 1 exports them so late that
    // the batch operation was already deleted
    final var rdbmsService = testApplication.getRdbmsService();
    final int partition = uniquePartitionId();
    final var config = new RdbmsWriterConfig.Builder().partitionId(partition).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        createHistoryCleanupService(rdbmsService, config, rdbmsWriter);
    final var auditLogReader = rdbmsService.getAuditLogReader();
    final OffsetDateTime createdBefore = OffsetDateTime.now();
    final OffsetDateTime old = createdBefore.minusDays(1);
    final var deletedBatchOperationKey = String.valueOf(CommonFixtures.nextKey());
    final var oldest =
        createBatchAuditLog(rdbmsWriter, deletedBatchOperationKey, partition, old.minusDays(1));
    final var older = createBatchAuditLog(rdbmsWriter, deletedBatchOperationKey, partition, old);
    final var recent =
        createBatchAuditLog(
            rdbmsWriter, deletedBatchOperationKey, partition, createdBefore.plusDays(1));
    final var otherType =
        AuditLogFixtures.createAndSaveAuditLog(
                rdbmsWriter,
                b ->
                    b.entityKey(deletedBatchOperationKey)
                        .entityType(AuditLogEntityType.PROCESS_INSTANCE)
                        .partitionId(partition)
                        .timestamp(old))
            .auditLogKey();

    // WHEN
    final int firstRun =
        historyCleanupService.deleteOrphanedBatchOperationAuditLogs(partition, createdBefore, 1);

    // THEN the limit holds, and the oldest goes first
    assertThat(firstRun).isEqualTo(1);
    assertThat(auditLogReader.getById(oldest, ResourceAccessChecks.disabled())).isNull();
    assertThat(auditLogReader.getById(older, ResourceAccessChecks.disabled())).isNotNull();

    // WHEN
    final int secondRun =
        historyCleanupService.deleteOrphanedBatchOperationAuditLogs(partition, createdBefore, 10);

    // THEN
    assertThat(secondRun).isEqualTo(1);
    assertThat(auditLogReader.getById(older, ResourceAccessChecks.disabled())).isNull();
    assertThat(auditLogReader.getById(recent, ResourceAccessChecks.disabled())).isNotNull();
    assertThat(auditLogReader.getById(otherType, ResourceAccessChecks.disabled())).isNotNull();
  }

  @TestTemplate
  public void shouldNotDeadlockWithFlushUpdatingBatchOperationsInOppositeOrder(
      final CamundaRdbmsTestApplication testApplication) throws Exception {
    // GIVEN two running batch operations, whose audit logs the cleanup reads in the order first,
    // second, and an audit log it deletes
    final var rdbmsService = testApplication.getRdbmsService();
    final int partition = uniquePartitionId();
    final var config = new RdbmsWriterConfig.Builder().partitionId(partition).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        createHistoryCleanupService(rdbmsService, config, rdbmsWriter);
    final OffsetDateTime createdBefore = OffsetDateTime.now();
    final var first =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b).batchOperationKey();
    final var second =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b).batchOperationKey();
    createBatchAuditLog(rdbmsWriter, first, partition, createdBefore.minusDays(3));
    createBatchAuditLog(rdbmsWriter, second, partition, createdBefore.minusDays(2));
    createBatchAuditLog(
        rdbmsWriter,
        String.valueOf(CommonFixtures.nextKey()),
        partition,
        createdBefore.minusDays(1));

    try (final var executor = Executors.newSingleThreadExecutor();
        final var flush =
            exporterMappers(testApplication)
                .sqlSessionFactory()
                .openSession(TransactionIsolationLevel.READ_COMMITTED)) {
      final var flushMapper = flush.getMapper(BatchOperationMapper.class);

      // WHEN a flush updates the second batch operation, the cleanup runs until it is done or waits
      // for the flush, and the flush then updates the first
      flushMapper.incrementFailedOperationsCount(second);
      final var cleanup =
          executor.submit(
              () ->
                  historyCleanupService.deleteOrphanedBatchOperationAuditLogs(
                      partition, createdBefore, 10));
      try {
        cleanup.get(2, TimeUnit.SECONDS);
      } catch (final TimeoutException e) {
        // SQL Server makes the cleanup's read wait for the flush to commit
      }

      // THEN neither is rolled back
      assertThatCode(
              () -> {
                flushMapper.incrementFailedOperationsCount(first);
                flush.commit();
              })
          .doesNotThrowAnyException();
      assertThat(cleanup.get(30, TimeUnit.SECONDS)).isEqualTo(1);
    }
  }

  @TestTemplate
  public void shouldCleanupBatchOperationRecreatedAfterItWasDeleted(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    // The lead dates the batch operation when it completes, fails or is canceled, and it is deleted
    // after its retention. A partition that is behind by more than that exports the creation only
    // then, which recreates the batch operation. No later record is sure to date it.
    final var rdbmsService = testApplication.getRdbmsService();
    final int partition = uniquePartitionId();
    final var config = new RdbmsWriterConfig.Builder().partitionId(partition).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        createHistoryCleanupService(rdbmsService, config, rdbmsWriter);
    final var batchOperationReader = rdbmsService.getBatchOperationReader();
    final var auditLogReader = rdbmsService.getAuditLogReader();
    final OffsetDateTime now = OffsetDateTime.now();
    final OffsetDateTime created =
        now.minus(HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL).minusDays(1);

    final var batchOperation =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var batchOperationKey = batchOperation.batchOperationKey();
    final var type = batchOperation.operationType();
    final var auditLogKey = createBatchAuditLog(rdbmsWriter, batchOperationKey, partition, created);
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(batchOperationKey, type, created);
    rdbmsWriter.flush();
    historyCleanupService.cleanupHistory(uniquePartitionId(), now);
    assertThat(batchOperationReader.findOne(batchOperationKey)).isEmpty();

    // WHEN
    BatchOperationFixtures.createAndSaveBatchOperation(
        rdbmsWriter,
        b ->
            b.batchOperationKey(batchOperationKey)
                .operationType(type)
                .historyCleanupDate(
                    historyCleanupService.cleanupDateForLateBatchOperation(type, created)));
    historyCleanupService.cleanupHistory(partition, now);

    // THEN it is kept for another retention
    assertThat(batchOperationReader.findOne(batchOperationKey)).isPresent();
    assertThat(auditLogReader.getById(auditLogKey, ResourceAccessChecks.disabled())).isNotNull();

    // WHEN
    historyCleanupService.cleanupHistory(
        partition, now.plus(HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL).plusMinutes(5));

    // THEN
    assertThat(batchOperationReader.findOne(batchOperationKey)).isEmpty();
    assertThat(auditLogReader.getById(auditLogKey, ResourceAccessChecks.disabled())).isNull();
  }

  @TestTemplate
  public void shouldNotDateExistingBatchOperationWhenAnotherPartitionExportsItsCreationLate(
      final CamundaRdbmsTestApplication testApplication) {
    // GIVEN a batch operation that still runs
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        createHistoryCleanupService(rdbmsService, config, rdbmsWriter);
    final OffsetDateTime now = OffsetDateTime.now();
    final var batchOperationKey =
        BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b).batchOperationKey();

    // WHEN
    BatchOperationFixtures.createAndSaveBatchOperation(
        rdbmsWriter,
        b -> b.batchOperationKey(batchOperationKey).historyCleanupDate(now.minusDays(1)));
    historyCleanupService.cleanupHistory(uniquePartitionId(), now);

    // THEN
    assertThat(rdbmsService.getBatchOperationReader().findOne(batchOperationKey)).isPresent();
  }

  @TestTemplate
  public void shouldDateBatchOperationIfUnset(final CamundaRdbmsTestApplication testApplication) {
    // GIVEN a batch operation without a cleanup date, and one the lead partition dated
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        new HistoryCleanupService(
            config,
            rdbmsWriter,
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getAuditLogReader());
    final var batchOperationReader = rdbmsService.getBatchOperationReader();
    final var undated = BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final var dated = BatchOperationFixtures.createAndSaveBatchOperation(rdbmsWriter, b -> b);
    final OffsetDateTime endDate = OffsetDateTime.now();
    final var retention = HistoryConfig.DEFAULT_BATCH_OPERATION_HISTORY_TTL;
    historyCleanupService.scheduleBatchOperationForHistoryCleanup(
        dated.batchOperationKey(), dated.operationType(), endDate);
    rdbmsWriter.flush();

    // WHEN another partition exports both cancels ten days later
    for (final var batchOperation : List.of(undated, dated)) {
      historyCleanupService.scheduleBatchOperationForHistoryCleanupIfUnset(
          batchOperation.batchOperationKey(), batchOperation.operationType(), endDate.plusDays(10));
    }
    rdbmsWriter.flush();

    // THEN the lead's date is kept, and the other batch operation expires ten days later
    historyCleanupService.cleanupHistory(
        uniquePartitionId(), endDate.plus(retention).plusSeconds(1));
    assertThat(batchOperationReader.findOne(dated.batchOperationKey())).isEmpty();
    assertThat(batchOperationReader.findOne(undated.batchOperationKey())).isPresent();
    historyCleanupService.cleanupHistory(
        uniquePartitionId(), endDate.plusDays(10).plus(retention).plusSeconds(1));
    assertThat(batchOperationReader.findOne(undated.batchOperationKey())).isEmpty();
  }

  @TestTemplate
  public void shouldNOTCleanupBatchOperations(final CamundaRdbmsTestApplication testApplication) {
    // GIVEN
    final var rdbmsService = testApplication.getRdbmsService();
    final var config = new RdbmsWriterConfig.Builder().partitionId(0).build();
    final var rdbmsWriter = rdbmsService.createWriter(config);
    final var historyCleanupService =
        createHistoryCleanupService(rdbmsService, config, rdbmsWriter);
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

  private static String createBatchAuditLog(
      final RdbmsWriters rdbmsWriter,
      final String batchOperationKey,
      final int partitionId,
      final OffsetDateTime timestamp) {
    return AuditLogFixtures.createAndSaveAuditLog(
            rdbmsWriter,
            b ->
                b.entityKey(batchOperationKey)
                    .entityType(AuditLogEntityType.BATCH)
                    .partitionId(partitionId)
                    .timestamp(timestamp))
        .auditLogKey();
  }

  /** Keeps the audit log entries of a test apart from those other tests write to the database. */
  private static int uniquePartitionId() {
    return ThreadLocalRandom.current().nextInt(1_000, 1_000_000);
  }

  private static RdbmsMapperBundle exporterMappers(
      final CamundaRdbmsTestApplication testApplication) {
    final Map<String, RdbmsMapperBundle> bundles =
        testApplication.bean("rdbmsExporterMapperBundles");
    return bundles.get(DEFAULT_PHYSICAL_TENANT_ID);
  }

  private static HistoryCleanupService createHistoryCleanupService(
      final RdbmsService rdbmsService,
      final RdbmsWriterConfig config,
      final RdbmsWriters rdbmsWriters) {
    return new HistoryCleanupService(
        config,
        rdbmsWriters,
        rdbmsService.getProcessInstanceReader(),
        rdbmsService.getAuditLogReader());
  }
}
