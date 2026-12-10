/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.physicaltenant;

import io.camunda.zeebe.qa.util.cluster.PhysicalTenantsITHelper.Storage;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.util.List;

final class RdbmsExporterThreadGroupIT extends AbstractExporterThreadGroupIT {

  @Override
  Storage storageFor(final String tenantId) {
    return Storage.rdbmsH2("exporter-workers-" + tenantId);
  }

  @Override
  List<String> workerPrefixes(final String tenantId) {
    return List.of(poolPrefix(tenantId) + "housekeeper");
  }

  @Override
  void assertExporterWorkers(
      final TestStandaloneBroker broker,
      final String tenantId,
      final ThreadGroup expectedGroup,
      final List<String> searchExporterIds) {
    // The pool is shared across exporter instances of this tenant and outlives any one exporter.
    // Its name identifies all of its workers, not just the always-present housekeeper.
    final var description = "RDBMS exporter pool for physical tenant " + tenantId;
    final var workers =
        awaitWorkers(tenantId, description, () -> snapshotWorkers(List.of(poolPrefix(tenantId))));
    assertWorkerGroups(workers, expectedGroup, description);
  }

  private static String poolPrefix(final String tenantId) {
    return "camunda-rdbms-exporter-" + tenantId + ":";
  }
}
