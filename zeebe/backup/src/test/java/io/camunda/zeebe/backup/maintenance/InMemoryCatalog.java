/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.maintenance;

import io.camunda.zeebe.backup.maintenance.BackupCatalog.Entry;
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Projection;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.segment.LogId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class InMemoryCatalog {
  private final Map<Long, Entry> live = new LinkedHashMap<>();
  private BackupCatalog catalog;

  InMemoryCatalog(final LogId logId, final UUID history) {
    catalog = new BackupCatalog(logId, history);
  }

  void confirm(final long position, final PreparedBackup proposal) {
    final var entry = Entry.from(position, proposal);
    catalog = catalog.confirm(entry);
    live.put(entry.id().checkpointId(), entry);
  }

  void delete(final long position, final long checkpointId) {
    catalog = catalog.delete(position, checkpointId, live.containsKey(checkpointId));
    live.remove(checkpointId);
  }

  Projection projection() {
    return catalog.projection(List.copyOf(live.values()));
  }
}
