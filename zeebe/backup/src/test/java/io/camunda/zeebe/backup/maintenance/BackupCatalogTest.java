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
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Entry;
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Projection;
import io.camunda.zeebe.backup.management.StreamingBackupCoordinator.PreparedBackup;
import io.camunda.zeebe.backup.segment.LogId;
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
  private final InMemoryCatalog catalog = new InMemoryCatalog(LOG_ID, ROOT);

  @Test
  void shouldNotPublishBeforeTheFirstDecisionAndRequireFullReplayWithoutASnapshot() {
    // given
    assertThatThrownBy(catalog::projection).hasMessageContaining("No confirmed backup");
    final var snapshotless = proposal(1, 0, 1);

    // when
    catalog.confirm(100, snapshotless);

    // then
    final var first = catalog.projection().lastConfirmed();
    assertThat(first.descriptor().snapshotId()).isEmpty();
    assertThat(first.requiredSegmentEnd()).isOne();
  }

  @Test
  void shouldOnlyDeleteALiveBackupAtANewerPosition() {
    // given
    catalog.confirm(100, proposal(1, 3, 2));
    catalog.confirm(110, proposal(2, 4, 3));
    catalog.confirm(120, proposal(3, 5, 4));
    final var before = catalog.projection();

    // when
    assertThatThrownBy(() -> catalog.delete(120, 1))
        .hasMessageContaining("decision position 120 must exceed revision 120");
    assertThatThrownBy(() -> catalog.delete(130, 4)).hasMessageContaining("Backup 4 is not live");
    catalog.delete(130, 2);
    assertThatThrownBy(() -> catalog.delete(140, 2)).hasMessageContaining("Backup 2 is not live");

    // then
    final var after = catalog.projection();
    assertThat(after.revision()).isEqualTo(130);
    assertThat(after.live()).containsExactly(before.live().getFirst(), before.live().getLast());
    assertThat(after.lastConfirmed()).isEqualTo(before.lastConfirmed());
  }

  @Test
  void shouldRecheckOverlappingProposalsEvenAfterDeletingEveryBackup() {
    // given
    final var delayed = proposal(2, 3, 3);
    catalog.confirm(100, proposal(1, 4, 3));
    final var published = catalog.projection();
    catalog.delete(110, 1);
    final var empty = catalog.projection();

    // when / then: regress one coordinate at a time
    assertThatThrownBy(() -> catalog.confirm(120, delayed))
        .hasMessageContaining("Backup 2")
        .hasMessageContaining("Regressing snapshotIndex: 3 < 4");
    assertThatThrownBy(() -> catalog.confirm(121, proposal(2, 4, 2)))
        .hasMessageContaining("Regressing requiredSegmentEnd: 2 < 3");
    assertThatThrownBy(() -> catalog.confirm(122, proposal(1, 5, 4, 12, 10)))
        .hasMessageContaining("Regressing checkpointId: 1 <= 1");
    assertThatThrownBy(() -> catalog.confirm(123, proposal(2, 5, 4, 11, 10)))
        .hasMessageContaining("Regressing checkpointPosition: 11 <= 11");
    assertThatThrownBy(() -> catalog.confirm(109, proposal(2, 5, 4)))
        .hasMessageContaining("decision position 109 must exceed revision 110");
    assertThat(catalog.projection()).isEqualTo(empty);
    assertThat(empty.live()).isEmpty();
    assertThat(published.live()).containsExactly(empty.lastConfirmed());

    // A rejected attempt does not consume the ID. The accepted retry cannot be replaced.
    catalog.confirm(123, proposal(2, 4, 3));
    assertThatThrownBy(() -> catalog.confirm(124, proposal(2, 5, 4)))
        .hasMessageContaining("Regressing checkpointId: 2 <= 2");
    final var replay = new InMemoryCatalog(LOG_ID, ROOT);
    replay.confirm(100, proposal(1, 4, 3));
    replay.delete(110, 1);
    replay.confirm(123, proposal(2, 4, 3));
    assertThat(replay.projection()).isEqualTo(catalog.projection());
  }

  @Test
  void shouldRejectProposalsFromAnotherPartitionClusterOrTenant() {
    // given
    final var prepared = proposal(1, 4, 3);
    final var otherPartition = new LogId(LOG_ID.clusterId(), LOG_ID.tenantId(), 2);
    final var otherCluster = new LogId("other", LOG_ID.tenantId(), LOG_ID.partitionId());
    final var otherTenant = new LogId(LOG_ID.clusterId(), "other", LOG_ID.partitionId());

    // when / then
    assertThatThrownBy(() -> new InMemoryCatalog(otherPartition, ROOT).confirm(100, prepared))
        .hasMessageContaining("partitionId 1 does not match catalog partition 2");
    assertThatThrownBy(() -> new InMemoryCatalog(otherCluster, ROOT).confirm(100, prepared))
        .hasMessageContaining("clusterId does not match catalog");
    assertThatThrownBy(() -> new InMemoryCatalog(otherTenant, ROOT).confirm(100, prepared))
        .hasMessageContaining("tenantId does not match catalog");
  }

  @Test
  void shouldAcceptSnapshotIdsWithOneConsistentSetOfDecimalDigits() {
    // given
    final var id = "4-1-8-8-0";

    // when / then
    assertThat(SnapshotInventory.parseId(id)).isNotNull();
    assertThat(SnapshotInventory.parseId("٤-١-٨-٨-٠")).isNotNull();
    assertThat(SnapshotInventory.parseId("۴-۱-۸-۸-۰-1a")).isNotNull();
    assertThat(SnapshotInventory.parseId(id + "-0")).isNotNull();
    assertThat(SnapshotInventory.parseId(id + "-abcdef09")).isNotNull();
    for (final var invalid :
        List.of(
            "04-1-8-8-0",
            "٤-1-٨-٨-٠",
            "٤-١-٠٨-٨-٠",
            "٤-١-٨-٨-٠-٢",
            "٤-١-٨-٨-٠-",
            "+4-1-8-8-0",
            "4-1-8-8-+0",
            id + "-",
            id + "-00",
            id + "-abcdef091",
            id + "-ABC",
            id + "-1-2",
            "invalid")) {
      assertThat(SnapshotInventory.parseId(invalid)).as(invalid).isNull();
    }
  }

  @Test
  void shouldRejectInconsistentOrMissingReplayProofs() {
    // given
    final var valid = proposal(1, 4, 3);
    final var wrongPosition = new PreparedBackup(valid.backup(), 1, -1, 4, OptionalLong.of(3));
    final var unknown = proposal(1, 4, 1, 11, 0);
    final var trimmed = new PreparedBackup(unknown.backup(), 1, -1, 4, OptionalLong.of(2));
    final var wrong =
        new PreparedBackup(valid.backup(), valid.firstLogPosition(), -1, 5, OptionalLong.of(3));
    final var missing =
        new PreparedBackup(valid.backup(), valid.firstLogPosition(), -1, 4, OptionalLong.empty());

    // when / then
    assertThatThrownBy(() -> catalog.confirm(95, proposal(0, 4, 3)))
        .hasMessageContaining("checkpointId must be positive");
    assertThatThrownBy(() -> catalog.confirm(96, proposal(1, Long.MAX_VALUE, 3)))
        .hasMessageContaining("snapshotIndex " + Long.MAX_VALUE + " outside");
    assertThatThrownBy(() -> catalog.confirm(97, proposal(1, 4, 3, 11, -1)))
        .hasMessageContaining("Malformed snapshotId");
    assertThatThrownBy(() -> catalog.confirm(98, proposal(1, 4, 3, 5, 8)))
        .hasMessageContaining("firstLogPosition 6 outside [1, 5]");
    assertThatThrownBy(() -> catalog.confirm(99, proposal(1, 4, 6, 12, 8)))
        .hasMessageContaining("Backup 1")
        .hasMessageContaining("requiredSegmentEnd 6 outside [1, 5]");
    assertThatThrownBy(() -> catalog.confirm(100, wrong))
        .hasMessageContaining("snapshotIndex 5 does not match snapshot ID index 4");
    assertThatThrownBy(() -> catalog.confirm(101, missing))
        .hasMessageContaining("Missing standalone replay proof");
    assertThatThrownBy(() -> catalog.confirm(102, wrongPosition))
        .hasMessageContaining("proposal firstLogPosition 1 does not match descriptor value 6");
    assertThatThrownBy(() -> catalog.confirm(103, trimmed))
        .hasMessageContaining("requiredSegmentEnd must be 1 without an exported position, got 2");
    catalog.confirm(104, unknown);
    assertThat(catalog.projection().lastConfirmed().requiredSegmentEnd()).isOne();
  }

  @Test
  void shouldRejectIncompleteSnapshotlessConfirmations() {
    // given
    final var empty = new BackupCatalog(LOG_ID, ROOT);

    // when / then
    assertThatThrownBy(() -> empty.confirm(snapshotless(" ", Instant.EPOCH, 1)))
        .hasMessageContaining("Missing or blank brokerVersion");
    assertThatThrownBy(() -> empty.confirm(snapshotless("8.11", null, 1)))
        .hasMessageContaining("Missing checkpointTimestamp");
    assertThatThrownBy(() -> empty.confirm(snapshotless("8.11", Instant.EPOCH, 2)))
        .hasMessageContaining("firstLogPosition must be 1 without an exported position");
  }

  private static Entry snapshotless(
      final String version, final Instant timestamp, final long first) {
    final var descriptor =
        new BackupDescriptorImpl(
            Optional.empty(),
            OptionalLong.of(first),
            10,
            1,
            version,
            timestamp,
            CheckpointType.MANUAL_BACKUP,
            Optional.of(ROOT),
            Optional.of(LOG_ID.clusterId()),
            Optional.of(LOG_ID.tenantId()));
    return new Entry(11, new BackupIdentifierImpl(0, LOG_ID.partitionId(), 1), descriptor, 0, 1);
  }

  @Test
  void shouldRejectUnorderedOrForeignEntriesAndMissingLatestConfirmation() {
    // given
    catalog.confirm(100, proposal(1, 3, 2));
    catalog.confirm(110, proposal(2, 4, 3));
    final var entries = catalog.projection().live();
    final var last = entries.getLast();
    final var malformed = new Entry(110, last.id(), last.descriptor(), 4, 6);

    // when / then
    assertThatThrownBy(() -> new Projection(LOG_ID, new UUID(0, 2), 110, last, entries))
        .hasMessageContaining("Backup 1")
        .hasMessageContaining("historyId does not match catalog");
    assertThatThrownBy(() -> new Projection(LOG_ID, ROOT, 120, malformed, List.of()))
        .hasMessageContaining("Backup 2")
        .hasMessageContaining("requiredSegmentEnd 6 outside [1, 5]");
    assertThatThrownBy(() -> new Projection(LOG_ID, ROOT, 110, last, entries.reversed()))
        .hasMessageContaining("Regressing confirmation position: 100 <= 110");
    assertThatThrownBy(() -> new Projection(LOG_ID, ROOT, 110, last, List.of()))
        .hasMessageContaining("missing");
    assertThatThrownBy(() -> new Projection(LOG_ID, ROOT, 109, last, entries))
        .hasMessageContaining("newer");
  }

  static PreparedBackup proposal(final long id, final long index, final long end) {
    return proposal(id, index, end, 10 + id, 2 * index);
  }

  private static PreparedBackup proposal(
      final long id, final long index, final long end, final long checkpoint, final long exported) {
    final long first = exported == 0 ? 1 : 2 * end;
    final var files = new NamedFileSetImpl(Map.of());
    final var descriptor =
        new BackupDescriptorImpl(
            index == 0
                ? Optional.empty()
                : Optional.of(index + "-1-" + (2 * index) + "-" + exported + "-0"),
            OptionalLong.of(first),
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
    return new PreparedBackup(backup, first, -1, index, OptionalLong.of(end));
  }
}
