/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.concurrency.flush;

import static io.camunda.it.rdbms.concurrency.kit.ControllableExporter.otherBrokersTableOrder;
import static io.camunda.it.rdbms.concurrency.kit.Database.H2;
import static io.camunda.it.rdbms.concurrency.kit.Database.MARIADB;
import static io.camunda.it.rdbms.concurrency.kit.Database.MSSQL;
import static io.camunda.it.rdbms.concurrency.kit.Database.MYSQL;
import static io.camunda.it.rdbms.concurrency.kit.Database.ORACLE;
import static io.camunda.it.rdbms.concurrency.kit.Database.POSTGRES;
import static io.camunda.it.rdbms.concurrency.kit.KitRecords.batchOperationCanceled;
import static io.camunda.it.rdbms.concurrency.kit.SyncPoint.statement;

import io.camunda.db.rdbms.write.queue.ContextType;
import io.camunda.it.rdbms.concurrency.kit.ControllableExporter;
import io.camunda.it.rdbms.concurrency.kit.FailsToday;
import io.camunda.it.rdbms.concurrency.kit.RdbmsConcurrencyKit;
import io.camunda.it.rdbms.concurrency.kit.RdbmsConcurrencyTest;
import io.camunda.it.rdbms.concurrency.kit.SyncPoint;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import org.junit.jupiter.api.TestTemplate;

/**
 * <b>Situation.</b> A batch operation b is canceled. The cancel is distributed to all partitions,
 * and the exporter of each one writes it in two tables: it sets b's state and history cleanup date
 * in BATCH_OPERATION, and the history cleanup date of b's audit log entries in AUDIT_LOG. Both rows
 * are shared: the BATCH_OPERATION row is b's, and b's audit log entries are written by partition 1
 * but updated by every partition. A flush writes table by table, in an order that differs between
 * brokers ({@link ContextType} grouped in a {@code HashMap}, see {@link
 * TableOrderAcrossBrokersConcurrencyIT}). So two brokers can lock b's rows in opposite order. This
 * is the cycle of #67730 (Oracle): {@code UPDATE AUDIT_LOG SET HISTORY_CLEANUP_DATE} on one broker,
 * {@code UPDATE BATCH_OPERATION} on the other.
 *
 * <p><b>How.</b> All exporters of a test run in one JVM, so partition 2 plays the other broker: it
 * writes its real queued statements in the opposite table order ({@link
 * ControllableExporter#flushInTableOrder}).
 *
 * <p><b>Interleaving</b> (time flows down; A and B are the two tables, in this JVM's order):
 *
 * <pre>
 *   P1 flush (this broker)            P2 flush (other broker)
 *   update b in A    holds it
 *                                     update b in B    holds it
 *   update b in B    waits for P2
 *                                     update b in A    waits for P1: deadlock
 * </pre>
 *
 * <p><b>Today.</b> Deadlock on every database.
 *
 * <p><b>Fix direction.</b> A fixed table order, e.g. an {@code EnumMap} instead of the {@code
 * HashMap}.
 */
@RdbmsConcurrencyTest
class BatchOperationAuditLogTableOrderConcurrencyIT {

  /** The update of b's row in either table. */
  private static final SyncPoint.Match SHARED_ROW =
      statement("BatchOperationMapper.updateCompleted")
          .or(statement("AuditLogMapper.updateAuditLogEntityHistoryCleanupDate"));

  @TestTemplate
  @FailsToday(
      on = {H2, POSTGRES, MYSQL, MARIADB, ORACLE, MSSQL},
      reason = "each flush holds b's row of its first table and needs the other one: deadlock")
  void shouldNotDeadlockWhenTwoBrokersCancelABatchOperationInDifferentTableOrder(
      final CamundaRdbmsTestApplication app) throws Exception {
    try (final var kit = new RdbmsConcurrencyKit(app)) {
      // given: batch operation b with its audit log entry (written by partition 1); both
      // partitions export the cancel of b
      final var p1 = kit.exporter(1);
      final var p2 = kit.exporter(2);
      final long b = p1.seedBatchOperation();
      // not an assertion: @FailsToday would take a failed one for the expected deadlock
      if (kit.count(
              "SELECT COUNT(*) FROM AUDIT_LOG WHERE ENTITY_TYPE = 'BATCH' AND ENTITY_KEY = '"
                  + b
                  + "'")
          == 0) {
        throw new IllegalStateException("no audit log entry of batch operation " + b);
      }
      p1.export(batchOperationCanceled(1, b));
      p2.export(batchOperationCanceled(2, b));
      final var otherBrokersTableOrder =
          otherBrokersTableOrder(ContextType.BATCH_OPERATION, ContextType.AUDIT_LOG);
      final var flush1 = kit.startFlush(p1);
      final var flush2 =
          kit.start(
              "P2 flush (other broker's table order)",
              () -> p2.flushInTableOrder(otherBrokersTableOrder));

      // when
      flush1.stepTo(SHARED_ROW); // P1 stops before b's row of its first table
      flush2.stepTo(SHARED_ROW); // P2 stops before b's row of the other table
      flush1.step(); // each updates and holds b's row of its first table
      flush2.step();
      flush1.release(); // each updates the row the other one holds: deadlock
      flush2.release();

      // then: no deadlock: both flushes committed, neither was chosen as the victim
      kit.assertNoErrors(flush1, flush2);
    }
  }
}
