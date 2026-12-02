/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.concurrency.batchoperation;

import static io.camunda.it.rdbms.concurrency.kit.Database.H2;
import static io.camunda.it.rdbms.concurrency.kit.Database.MARIADB;
import static io.camunda.it.rdbms.concurrency.kit.Database.MSSQL;
import static io.camunda.it.rdbms.concurrency.kit.Database.MYSQL;
import static io.camunda.it.rdbms.concurrency.kit.Database.ORACLE;
import static io.camunda.it.rdbms.concurrency.kit.Database.POSTGRES;
import static io.camunda.it.rdbms.concurrency.kit.KitRecords.batchOperationSuspended;
import static io.camunda.it.rdbms.concurrency.kit.SyncPoint.statement;

import io.camunda.it.rdbms.concurrency.kit.FailsToday;
import io.camunda.it.rdbms.concurrency.kit.RdbmsConcurrencyKit;
import io.camunda.it.rdbms.concurrency.kit.RdbmsConcurrencyTest;
import io.camunda.it.rdbms.concurrency.kit.SyncPoint;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import org.junit.jupiter.api.TestTemplate;

/**
 * <b>Situation.</b> Two batch operations b1 and b2 are suspended (or resumed, or canceled) at the
 * same time. Each command is processed on the partition that received it and distributed to the
 * other partitions, so the partitions see the two lifecycle records in different order: the one
 * that received b1's command sees b1 first, the one that received b2's sees b2 first. For each
 * record the exporter updates the state of the batch operation (one shared BATCH_OPERATION row per
 * batch operation, written by every partition), in the order the records arrive. This is the cycle
 * the deadlock graphs of #58634 show (PostgreSQL and Oracle): exporters of different partitions,
 * all on {@code UPDATE BATCH_OPERATION SET STATE, END_DATE}, each waiting for a row another holds.
 *
 * <p><b>Interleaving</b> (time flows down):
 *
 * <pre>
 *   P1 flush                          P2 flush
 *   update b1      holds b1
 *                                     update b2      holds b2
 *   update b2      waits for P2
 *                                     update b1      waits for P1: deadlock
 * </pre>
 *
 * <p><b>Today.</b> Deadlock on every database.
 *
 * <p><b>Fix direction.</b> Update the batch operation rows of one flush in key order (then both
 * partitions lock b1 before b2).
 */
@RdbmsConcurrencyTest
class BatchOperationLifecycleConcurrencyIT {

  private static final SyncPoint.Match UPDATE_STATE =
      statement("BatchOperationMapper.updateCompleted");

  @TestTemplate
  @FailsToday(
      on = {H2, POSTGRES, MYSQL, MARIADB, ORACLE, MSSQL},
      reason = "the flushes update the state of b1 and b2 in opposite order: deadlock")
  void shouldNotDeadlockWhenTwoPartitionsSuspendTwoBatchOperationsInOppositeOrder(
      final CamundaRdbmsTestApplication app) throws Exception {
    try (final var kit = new RdbmsConcurrencyKit(app)) {
      // given: batch operations b1 and b2; P1 gets the suspends of b1, b2, P2 those of b2, b1
      final var p1 = kit.exporter(1);
      final var p2 = kit.exporter(2);
      final long b1 = p1.seedBatchOperation();
      final long b2 = p1.seedBatchOperation();
      p1.export(batchOperationSuspended(1, b1), batchOperationSuspended(1, b2));
      p2.export(batchOperationSuspended(2, b2), batchOperationSuspended(2, b1));
      final var flush1 = kit.startFlush(p1);
      final var flush2 = kit.startFlush(p2);

      // when
      flush1.stepTo(UPDATE_STATE); // P1 stops before updating b1
      flush2.stepTo(UPDATE_STATE); // P2 stops before updating b2
      flush1.step(); // P1 updates b1 and holds its row lock
      flush2.step(); // P2 updates b2 and holds its row lock
      flush1.release(); // P1 updates b2: waits for P2
      flush2.release(); // P2 updates b1: waits for P1, the database detects the deadlock

      // then: no deadlock: both flushes committed, neither was chosen as the victim
      kit.assertNoErrors(flush1, flush2);
    }
  }
}
