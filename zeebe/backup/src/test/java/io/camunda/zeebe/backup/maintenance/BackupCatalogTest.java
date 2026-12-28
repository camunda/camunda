/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.maintenance;

import static io.camunda.zeebe.backup.log.TestBackupLog.LOG_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Projection;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class BackupCatalogTest {
  private static final UUID ROOT = new UUID(0, 1);
  private final BackupCatalog catalog = new BackupCatalog(LOG_ID, ROOT);

  @Test
  void shouldRecheckOverlappingProposalsEvenAfterDeletingEveryBackup() {
    // given
    final var delayed = proposal(2, 3, 3);
    catalog.confirm(100, proposal(1, 4, 3));
    final var published = catalog.projection();
    catalog.delete(110, 1);
    final var empty = catalog.projection();

    // when / then: regress one coordinate at a time
    assertThatThrownBy(() -> catalog.confirm(120, delayed)).hasMessageContaining("Regressing");
    assertThatThrownBy(() -> catalog.confirm(121, proposal(2, 4, 2)))
        .hasMessageContaining("Regressing");
    assertThatThrownBy(() -> catalog.confirm(122, proposal(1, 5, 4, 12)))
        .hasMessageContaining("Regressing");
    assertThatThrownBy(() -> catalog.confirm(109, proposal(2, 5, 4)))
        .hasMessageContaining("Invalid confirmation");
    assertThat(catalog.projection()).isEqualTo(empty);
    assertThat(empty.live()).isEmpty();
    assertThat(published.live()).containsExactly(empty.lastConfirmed());

    // A rejected attempt does not consume the ID. The accepted retry cannot be replaced.
    catalog.confirm(123, proposal(2, 4, 3));
    assertThatThrownBy(() -> catalog.confirm(124, proposal(2, 5, 4)))
        .hasMessageContaining("Regressing");
    final var replay = new BackupCatalog(LOG_ID, ROOT);
    replay.confirm(100, proposal(1, 4, 3));
    replay.delete(110, 1);
    replay.confirm(123, proposal(2, 4, 3));
    assertThat(replay.projection()).isEqualTo(catalog.projection());
  }

  @Test
  void shouldRejectWrongSnapshotIndexOrMissingProof() {
    // given
    final var valid = proposal(1, 4, 3);
    final var wrong =
        new PreparedBackup(valid.backup(), valid.firstLogPosition(), -1, 5, OptionalLong.of(3));
    final var missing =
        new PreparedBackup(valid.backup(), valid.firstLogPosition(), -1, 4, OptionalLong.empty());

    // when / then
    assertThatThrownBy(() -> catalog.confirm(100, wrong)).hasMessageContaining("Invalid snapshot");
    assertThatThrownBy(() -> catalog.confirm(101, missing))
        .hasMessageContaining("Missing standalone");
  }

  @Test
  void shouldRejectUnorderedOrForeignEntriesAndMissingLatestConfirmation() {
    // given
    catalog.confirm(100, proposal(1, 3, 2));
    catalog.confirm(110, proposal(2, 4, 3));
    final var entries = catalog.projection().live();
    final var last = entries.getLast();

    // when / then
    assertThatThrownBy(() -> new Projection(LOG_ID, ROOT, 110, last, entries.reversed()))
        .hasMessageContaining("Regressing");
    assertThatThrownBy(() -> new Projection(LOG_ID, ROOT, 110, last, List.of()))
        .hasMessageContaining("missing");
    assertThatThrownBy(() -> new Projection(LOG_ID, new UUID(0, 2), 110, last, entries))
        .hasMessageContaining("Invalid streaming");
    assertThatThrownBy(() -> new Projection(LOG_ID, ROOT, 109, last, entries))
        .hasMessageContaining("newer");
  }

  static PreparedBackup proposal(final long id, final long index, final long end) {
    return proposal(id, index, end, 10 + id);
  }

  private static PreparedBackup proposal(
      final long id, final long index, final long end, final long checkpoint) {
    final var files = new NamedFileSetImpl(Map.of());
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.of(index + "-1-" + (2 * index) + "-" + (2 * index) + "-0"),
            OptionalLong.of(2 * end),
            checkpoint,
            1,
            "8.11",
            Instant.EPOCH,
            CheckpointType.MANUAL_BACKUP,
            Optional.of(ROOT),
            Optional.of(LOG_ID.clusterId()),
            Optional.of(LOG_ID.tenantId()));
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(0, LOG_ID.partitionId(), id), descriptor, files, files);
    return new PreparedBackup(backup, 2 * end, -1, index, OptionalLong.of(end));
  }
}
