/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.maintenance;

import static io.camunda.zeebe.backup.api.BackupStatusCode.COMPLETED;
import static io.camunda.zeebe.backup.api.BackupStatusCode.DELETED;
import static io.camunda.zeebe.backup.api.BackupStatusCode.FAILED;
import static io.camunda.zeebe.backup.api.BackupStatusCode.IN_PROGRESS;
import static io.camunda.zeebe.backup.log.TestBackupLog.LOG_ID;
import static io.camunda.zeebe.backup.log.TestBackupLog.entry;
import static io.camunda.zeebe.backup.log.TestBackupLog.put;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupStatusImpl;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.segment.ManifestCodec;
import io.camunda.zeebe.backup.segment.SnapshotManifest;
import io.camunda.zeebe.backup.upload.SnapshotArchive;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.stream.LongStream;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class RetentionSweepTest {
  private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
  private static final UUID ROOT = new UUID(0, 1);
  private static final Duration GRACE = Duration.ofMinutes(5);
  private static final String SST = "000007.sst";

  // Each minute, archive a snapshot, stream three more entries, then take or delete a backup.
  // Two records per index make position/index mix-ups observable, including across forks.
  @Property(tries = 80)
  void shouldKeepExactlyTheRestorableSuffix(
      @ForAll @Size(min = 2, max = 7) final List<@IntRange(min = 0, max = 7) Integer> steps,
      @ForAll final boolean legacy,
      @ForAll @IntRange(min = 5, max = 12) final int graceMinutes) {
    // given
    final var log = new Log();
    final var expected = new HashSet<String>();
    expected.add(LOG_ID.historyManifestKey(ROOT));
    final var segments = new ArrayList<String>();
    final var dead = new UUID(2, 0);
    log.history(HistoryManifest.root(dead, 1, START.minusSeconds(1)));
    log.segment(dead, 1);
    final int sweepMinute = 12;
    final int lastAged = Math.min(steps.size() - 1, sweepMinute - graceMinutes);
    // A fork after the cutoff has no aged snapshot of its own yet.
    final boolean freshFork =
        steps.subList(lastAged + 1, steps.size()).stream().anyMatch(a -> (a & 1) != 0);
    final int anchor = freshFork ? 0 : lastAged;
    UUID history = ROOT;
    int first = legacy || freshFork ? 0 : Integer.MAX_VALUE;
    if (legacy) {
      log.backup(Optional.empty(), Optional.empty(), 2, 1, COMPLETED);
    }
    for (int i = 0; i < steps.size(); i++) {
      log.now = START.plus(Duration.ofMinutes(i));
      final int action = steps.get(i);
      final int index = i * 3 + 1;
      if ((action & 1) != 0) {
        final var child = new UUID(1, index);
        log.history(
            HistoryManifest.fork(
                child, 1, history, index - 1, 2L * (index - 1), START.plusSeconds(index)));
        expected.add(LOG_ID.historyManifestKey(child));
        history = child;
      }
      final var snapshot = log.snapshot(history, index, index * 2L);
      final boolean deleted = (action & 2) != 0;
      if (!deleted || i >= anchor) {
        expected.addAll(SnapshotArchive.objectKeys(LOG_ID, snapshot));
        // The anchor can advertise position 2 * index in its own segment. A listed backup
        // below the anchor advertises 2 * index + 1 in the following segment.
        first = Math.min(first, i == anchor ? index - 1 : index);
      }
      for (int n = index; n <= index + 2; n++) {
        segments.add(log.segment(history, n));
      }
      if ((action & 4) != 0) {
        final var incomplete = LOG_ID.snapshotPrefix(id(index + 1)) + SST;
        log.store.put(incomplete, new byte[0]);
        if (i > lastAged) {
          expected.add(incomplete);
        }
      }
      log.backup(
          Optional.of(history),
          Optional.of(snapshot.snapshotId()),
          2L * (index + 2),
          2L * index + 1,
          deleted ? DELETED : COMPLETED);
    }
    expected.addAll(segments.subList(first, segments.size()));

    // when
    final var result =
        log.sweep(Duration.ofMinutes(graceMinutes), START.plus(Duration.ofMinutes(sweepMinute)));

    // then
    assertThat(result.brokenBackups()).isEmpty();
    assertThat(log.keys()).containsExactlyInAnyOrderElementsOf(expected);
    final var reader = new BackupLogView(log.store);
    for (final var status : log.statuses) {
      final var descriptor = status.descriptor().orElseThrow();
      if (status.statusCode() == COMPLETED && descriptor.historyId().isPresent()) {
        final var manifest =
            new SnapshotArchive(log.store)
                .getManifest(LOG_ID, descriptor.snapshotId().orElseThrow())
                .orElseThrow();
        final var restored = new ArrayList<Long>();
        reader.streamUntilPosition(
            LOG_ID,
            descriptor.historyId().orElseThrow(),
            legacy ? 2 : manifest.index() + 1,
            descriptor.checkpointPosition(),
            e -> restored.add(e.index()));
        assertThat(restored.getLast() * 2).isEqualTo(descriptor.checkpointPosition());
      }
    }
  }

  @Property(tries = 20)
  void shouldReportEachBrokenBackupWithoutDeleting(
      @ForAll @IntRange(min = 2, max = 6) final int missing,
      @ForAll final boolean removeManifest,
      @ForAll final boolean wrongLineage) {
    // given
    final var log = new Log();
    final var sibling = new UUID(1, 1);
    log.history(HistoryManifest.root(sibling, 1, START.minusSeconds(1)));
    final var snapshot = log.snapshot(wrongLineage ? sibling : ROOT, 1, 2);
    for (int i = 1; i <= 6; i++) {
      if (removeManifest || i != missing) {
        log.segment(ROOT, i);
      }
    }
    if (removeManifest) {
      log.store.delete(LOG_ID.snapshotManifestKey(snapshot.snapshotId()));
    }
    for (int i = 2; i <= 6; i++) {
      log.backup(Optional.of(ROOT), Optional.of(snapshot.snapshotId()), i * 2L, 3, COMPLETED);
    }
    log.store.put(LOG_ID.snapshotPrefix(id(9)) + SST, new byte[0]);
    final var before = log.keys();

    // when
    final var result = log.sweep();

    // then
    assertThat(result.brokenBackups())
        .containsExactlyElementsOf(
            log.statuses.stream()
                .filter(
                    s -> removeManifest || wrongLineage || s.id().checkpointId() >= missing * 2L)
                .map(BackupStatus::id)
                .toList());
    assertThat(log.keys()).isEqualTo(before);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldRejectCheckpointsInOrBeyondAPositionGap(final boolean acrossFork) {
    // given: contiguous indices but no records at positions 3 and 4
    final var log = new Log();
    final var history = acrossFork ? new UUID(1, 1) : ROOT;
    if (acrossFork) {
      log.history(HistoryManifest.fork(history, 1, ROOT, 1, 2, START));
    }
    log.segment(ROOT, 1);
    put(log.store, history, List.of(entry(2, 5, 2, 1, 8)));
    log.backup(Optional.of(history), Optional.empty(), 6, 1, COMPLETED);
    log.backup(Optional.of(history), Optional.empty(), 4, 1, COMPLETED);
    log.backup(Optional.of(history), Optional.empty(), 2, 1, COMPLETED);
    log.store.put(LOG_ID.snapshotPrefix(id(9)) + SST, new byte[0]);
    final var before = log.keys();

    // when / then
    assertThat(log.sweep().brokenBackups())
        .containsExactly(log.statuses.get(0).id(), log.statuses.get(1).id());
    assertThat(log.keys()).isEqualTo(before);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldRejectACheckpointBeforeTheFirstReplayRecord(final boolean cached) {
    // given: replay after the snapshot starts at position 5, not 4
    final var log = new Log();
    final var snapshot = log.snapshot(ROOT, 1, -1);
    put(log.store, ROOT, List.of(entry(2, 5, 2, 1, 8)));
    if (cached) {
      log.backup(Optional.of(ROOT), Optional.of(snapshot.snapshotId()), 6, 5, COMPLETED);
    }
    log.backup(Optional.of(ROOT), Optional.of(snapshot.snapshotId()), 4, 5, COMPLETED);

    // when / then
    assertThat(log.sweep().brokenBackups()).containsExactly(log.statuses.getLast().id());
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 1, 3})
  void shouldRejectAParentEndingAtTheWrongForkPosition(final int records) {
    // given: the whole parent object belongs to the stretch, so its last position must be 2
    final var log = new Log();
    final var fork = new UUID(1, 1);
    log.history(HistoryManifest.fork(fork, 1, ROOT, 1, 2, START));
    put(log.store, ROOT, List.of(entry(1, 1, records, 1, 8)));
    log.segment(fork, 2);
    log.backup(Optional.of(fork), Optional.empty(), 4, 1, COMPLETED);

    // when / then
    assertThat(log.sweep().brokenBackups()).containsExactly(log.statuses.getFirst().id());
  }

  @Test
  void shouldAcceptAContinuousSuffixOfAnOverlappingSegment() {
    // given
    final var log = new Log();
    log.segment(ROOT, 1);
    put(log.store, ROOT, List.of(entry(1, 1, 2, 1, 8), entry(2, 3, 2, 1, 8)));
    log.backup(Optional.of(ROOT), Optional.empty(), 4, 1, COMPLETED);

    // when / then
    assertThat(log.sweep().brokenBackups()).isEmpty();
  }

  @Test
  void shouldIgnoreAFailedBackupWithoutADescriptor() {
    // given
    final var log = new Log();
    log.store.put(LOG_ID.snapshotPrefix(id(1)) + SST, new byte[0]);
    log.statuses.add(
        new BackupStatusImpl(
            new BackupIdentifierImpl(0, 1, 2),
            Optional.empty(),
            FAILED,
            Optional.of("Failed before saving the descriptor"),
            Optional.of(START),
            Optional.of(START)));

    // when
    final var result = log.sweep();

    // then
    assertThat(result.brokenBackups()).isEmpty();
    assertThat(log.keys()).containsExactly(LOG_ID.historyManifestKey(ROOT));
  }

  @Test
  void shouldKeepACompletedBackupReportedAsFailedUntilReplicationRecovers() {
    // given: replication changes the reported status, not the stored descriptor
    final var log = new Log();
    final var snapshot = log.snapshot(ROOT, 1, 2);
    log.snapshot(ROOT, 3, 6);
    for (int i = 1; i <= 4; i++) {
      log.segment(ROOT, i);
    }
    log.backup(Optional.of(ROOT), Optional.of(snapshot.snapshotId()), 4, 3, FAILED);

    // when
    log.sweep();

    // then
    assertThat(log.replayPublishedBackup()).containsExactly(2L);
  }

  @Test
  void shouldReclaimSupersededSnapshotsAndLogWhileUploadsOutpaceGrace() {
    // given: snapshots every five minutes, with a lagging exporter on the newest
    final var log = new Log();
    final var segments = new ArrayList<String>();
    final var expected = new HashSet<String>();
    expected.add(LOG_ID.historyManifestKey(ROOT));
    for (int i = 1; i <= 5; i++) {
      log.now = START.plus(Duration.ofMinutes(5L * i));
      segments.add(log.segment(ROOT, i));
      final var snapshot = log.snapshot(ROOT, i, i == 5 ? 4 : 2L * i);
      if (i >= 3) {
        expected.addAll(SnapshotArchive.objectKeys(LOG_ID, snapshot));
      }
    }

    // when
    final var result = log.sweep(Duration.ofMinutes(10), log.now);

    // then: snapshot 3 has aged, but snapshot 5 can advertise position 4 at index 2
    assertThat(result.snapshots()).isEqualTo(2);
    assertThat(result.segments()).isOne();
    expected.addAll(segments.subList(1, 5));
    assertThat(log.keys()).containsExactlyInAnyOrderElementsOf(expected);
  }

  @Test
  void shouldGateTheEntireSnapshotByBothManifestTimesAndDeleteMarkerFirst() {
    // given
    final var log = new Log();
    final var old = log.snapshot(ROOT, 1, 2);
    final var oldKeys = SnapshotArchive.objectKeys(LOG_ID, old);
    final var segment = log.segment(ROOT, 1);
    log.now = START.plus(GRACE);
    final var newer = log.snapshot(ROOT, 2, 4);
    log.segment(ROOT, 3);
    log.snapshot(ROOT, 0, 0);
    final var deletes = log.trackDeletes();

    // when
    log.sweep();
    assertThat(deletes).isEmpty();
    log.now = log.now.plusSeconds(30);
    log.snapshot(ROOT, 0, 0);
    final var result = log.sweep(GRACE, START.plus(GRACE.multipliedBy(2)));

    // then
    assertThat(result.snapshots()).isOne();
    assertThat(deletes).containsExactly(List.of(oldKeys.getLast()), List.of(oldKeys.getFirst()));
    assertThat(log.keys()).contains(segment);
    assertThat(log.keys()).containsAll(SnapshotArchive.objectKeys(LOG_ID, newer));
  }

  @ParameterizedTest
  @CsvSource({"true, 2, 9", "false, 2, 9", "true, 8, 3"})
  void shouldKeepTheEarlierOfExporterAndDescriptorStartsAfterPreparation(
      final boolean prepared, final long exported, final long first) {
    // given
    final var log = new Log();
    final var pending = log.snapshot(ROOT, 1, 2);
    final var backup = log.snapshot(ROOT, 4, exported);
    log.snapshot(ROOT, 5, 10);
    final var segments = new ArrayList<String>();
    for (int i = 1; i <= 6; i++) {
      segments.add(log.segment(ROOT, i));
    }
    log.backup(Optional.of(ROOT), Optional.of(backup.snapshotId()), 10, first, COMPLETED);
    log.backup(
        prepared ? Optional.of(ROOT) : Optional.empty(),
        prepared ? Optional.of(pending.snapshotId()) : Optional.empty(),
        12,
        3,
        IN_PROGRESS);

    // when
    log.sweep();
    assertThat(log.keys())
        .containsAll(SnapshotArchive.objectKeys(LOG_ID, pending))
        .containsAll(segments);
    log.statuses.removeLast();
    log.sweep();

    // then
    assertThat(log.keys()).doesNotContain(segments.getFirst()).containsAll(segments.subList(1, 6));
  }

  @Test
  void shouldLeaveUnknownFilesAndOtherTenantsUntouchedAcrossPages() {
    // given
    final var log = new Log();
    final var old = log.snapshot(ROOT, 1, 2);
    log.snapshot(ROOT, 3, 6);
    final var incomplete = LOG_ID.snapshotPrefix(id(2));
    final var foreign =
        List.of(
            "contents/1/2/0/000007.sst",
            "cluster/tenant/1/snapshots.latest",
            LOG_ID.snapshotManifestsPrefix() + "nested/" + id(2) + ".json",
            LOG_ID.snapshotPrefix(id(2) + "-0001") + SST,
            LOG_ID.snapshotPrefix(id(2) + "-123456789") + SST,
            LOG_ID.snapshotPrefix(id(2) + "-tag") + SST,
            LOG_ID.snapshotPrefix(id(2) + "-A") + SST,
            LOG_ID.snapshotDataPrefix() + "!future",
            incomplete + "OPTIONS-backup",
            incomplete + "MANIFEST-",
            LOG_ID.snapshotPrefix("future") + SST,
            LOG_ID.snapshotManifestKey("0-future"),
            incomplete + "other.checksum",
            LOG_ID.snapshotPrefix(old.snapshotId()) + "unknown.bin",
            incomplete + "000001.future",
            incomplete + "nested/" + SST,
            LOG_ID.segmentsPrefix(ROOT) + "unknown.seg",
            LOG_ID.historyManifestKey(ROOT) + ".hint",
            "cluster/tenant/histories/!future",
            "cluster/tenant/histories/!not-a-uuid/1.json",
            "cluster/tenant/histories/!nested/" + ROOT + "/1.json");
    foreign.forEach(k -> log.store.put(k, new byte[0]));
    for (final var other :
        List.of(
            new LogId("cluster", "tenant-child", 1),
            new LogId("cluster", "tenant/nested", 1),
            new LogId("cluster", "tenant", 10))) {
      log.store.put(other.historyManifestKey(ROOT), new byte[0]);
      log.store.put(BackupSegmentKey.random(other, ROOT, 1).key(), new byte[0]);
      log.store.put(other.snapshotPrefix(id(2)) + SST, new byte[0]);
    }
    final var expected = new HashSet<>(log.keys());
    expected.removeAll(SnapshotArchive.objectKeys(LOG_ID, old));
    for (int i = 0; i < 1001; i++) {
      log.store.put(incomplete + i + ".sst", new byte[0]);
    }
    log.now = START.plus(GRACE);
    // The fresh key sorts after 0.sst but before the rest, including the next page.
    log.store.put(incomplete + SST, new byte[0]);

    // when
    assertThat(log.sweep().incompleteUploads()).isZero();
    assertThat(log.keys()).hasSize(expected.size() + 1002);
    final var result = log.sweep(GRACE, log.now.plus(GRACE));

    // then
    assertThat(result.incompleteUploads()).isOne();
    assertThat(log.keys()).containsExactlyInAnyOrderElementsOf(expected);
  }

  @Test
  void shouldChooseLatestLeafEvenWithNewerAncestorAndFreshDeadSegments() {
    // given
    final var log = new Log();
    final var active = new UUID(-1, 0);
    final var dead = new UUID(1, 0);
    log.history(HistoryManifest.root(ROOT, 1, START.plusSeconds(10)));
    log.history(HistoryManifest.fork(active, 1, ROOT, 1, 2, START));
    log.history(HistoryManifest.fork(dead, 1, ROOT, 1, 2, START));
    log.snapshot(ROOT, 1, 2);
    log.snapshot(dead, 3, 6);
    final var live = log.segment(active, 2);
    log.now = START.plus(GRACE);
    final var recent = log.segment(dead, 3);

    // when
    log.sweep();
    assertThat(log.keys()).contains(recent, LOG_ID.historyManifestKey(dead));
    log.sweep(GRACE, log.now.plus(GRACE));

    // then
    assertThat(log.keys())
        .contains(
            live,
            LOG_ID.historyManifestKey(active),
            LOG_ID.historyManifestKey(ROOT),
            LOG_ID.snapshotManifestKey(id(1)))
        .doesNotContain(recent, LOG_ID.historyManifestKey(dead), LOG_ID.snapshotManifestKey(id(3)));
  }

  @Test
  void shouldNotElectAPinnedParentWhenItsLastChildExpires() {
    // given: the parent is newer than the active leaf but its own child is older
    final var log = new Log();
    final var active = new UUID(1, 1);
    final var parent = new UUID(1, 2);
    final var child = new UUID(1, 3);
    log.history(HistoryManifest.fork(active, 1, ROOT, 0, 0, START.plusSeconds(2)));
    log.history(HistoryManifest.fork(parent, 1, ROOT, 0, 0, START.plusSeconds(3)));
    log.history(HistoryManifest.fork(child, 1, parent, 1, 2, START.plusSeconds(1)));
    log.segment(parent, 1);
    log.backup(Optional.of(parent), Optional.empty(), 2, 1, COMPLETED);
    final var obsolete = log.segment(child, 2);
    final var snapshot = log.snapshot(active, 4, 8);
    final var tail = log.segment(active, 5);

    // when
    assertThat(log.sweep().brokenBackups()).isEmpty();
    assertThat(log.sweep().brokenBackups()).isEmpty();

    // then
    assertThat(log.keys())
        .contains(LOG_ID.historyManifestKey(active), tail)
        .containsAll(SnapshotArchive.objectKeys(LOG_ID, snapshot))
        .doesNotContain(obsolete);
  }

  @Test
  void shouldKeepTheSameLeafAfterEveryPrefixOfChildFirstDeletes() {
    // given: even an unreferenced parent would win the UUID tie between child and parent deletes
    final var log = new Log();
    final var active = HistoryManifest.root(new UUID(1, 1), 1, START);
    final var parent = HistoryManifest.root(new UUID(-1, 1), 1, START);
    final var remaining =
        new ArrayList<HistoryManifest>(
            List.of(
                HistoryManifest.root(ROOT, 1, START),
                active,
                parent,
                HistoryManifest.fork(
                    new UUID(1, 2), 1, parent.historyId(), 0, 0, START.minusSeconds(1)),
                HistoryManifest.fork(
                    new UUID(1, 3), 1, parent.historyId(), 0, 0, START.minusSeconds(1))));
    remaining.forEach(log::history);
    final var deletes = log.trackDeletes();

    // when
    final var result = log.sweep();

    // then: simulate interruption after each completed delete, not just a clean pass
    for (final var batch : deletes) {
      remaining.removeIf(history -> batch.contains(LOG_ID.historyManifestKey(history.historyId())));
      assertThat(HistoryManifest.latest(remaining)).contains(active);
    }
    assertThat(result.histories()).isEqualTo(2);
  }

  @Test
  void shouldKeepTheAdvertisedStartOfABackupPublishedDuringInventory() {
    // given: the newest snapshot is already aged. The coordinator can still advertise position 8.
    final var log = new Log();
    final var snapshot = log.snapshot(ROOT, 4, 8);
    final var obsolete = log.segment(ROOT, 3);
    log.segment(ROOT, 4);
    log.segment(ROOT, 5);
    log.now = START.plus(GRACE);
    when(log.backups.list(any()))
        .thenAnswer(
            ignored -> {
              final var listed = List.copyOf(log.statuses);
              log.backup(Optional.of(ROOT), Optional.of(snapshot.snapshotId()), 10, 8, COMPLETED);
              return CompletableFuture.completedFuture(listed);
            });

    // when
    log.sweep();

    // then
    assertThat(log.replayPublishedBackup()).containsExactly(4L, 5L);
    assertThat(log.keys()).doesNotContain(obsolete);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldSkipAllDeletesWhenAnUnlistedSnapshotIsPublished(final boolean afterDataListing) {
    // given: the new snapshot reuses the index but exporter progress regresses to zero
    final var log = new Log();
    log.snapshot(ROOT, 1, 2);
    log.snapshot(ROOT, 4, 8);
    for (int i = 1; i <= 6; i++) {
      log.segment(ROOT, i);
    }
    log.history(HistoryManifest.root(new UUID(2, 0), 1, START.minusSeconds(1)));
    log.store.put(LOG_ID.snapshotPrefix(id(3)) + SST, new byte[0]);
    final var snapshot =
        new SnapshotManifest(
            "4-1-10-0-0",
            4,
            1,
            10,
            0,
            10,
            10,
            Optional.of(ROOT),
            START.plus(GRACE),
            List.of(new SnapshotManifest.FileEntry(SST, 0)));
    final var file = LOG_ID.snapshotPrefix(snapshot.snapshotId()) + SST;
    if (afterDataListing) {
      // The recheck will see a fresh overwrite of this aged partial upload.
      log.store.put(file, new byte[0]);
    }
    final var before = log.keys();
    final var publishAfter =
        afterDataListing ? LOG_ID.snapshotDataPrefix() : LOG_ID.snapshotManifestsPrefix();
    log.now = START.plus(GRACE);
    log.wrap(
        new ForwardingObjectStore(log.store) {
          @Override
          public List<StoredObject> list(
              final String prefix, final String cursor, final int limit) {
            final var page = super.list(prefix, cursor, limit);
            if (prefix.equals(publishAfter)) {
              log.store.put(file, new byte[0]);
              log.store.put(LOG_ID.snapshotManifestKey(snapshot.snapshotId()), snapshot.toJson());
              log.backup(Optional.of(ROOT), Optional.of(snapshot.snapshotId()), 12, 1, COMPLETED);
            }
            return page;
          }
        });

    // when
    final var result = log.sweep();

    // then
    assertThat(log.replayPublishedBackup()).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
    assertThat(result).isEqualTo(new RetentionSweep.Result(0, 0, 0, 0, List.of()));
    assertThat(log.keys())
        .containsAll(before)
        .containsAll(SnapshotArchive.objectKeys(LOG_ID, snapshot));
  }

  @Test
  void shouldAbortBeforeAnyDeletesOnFailedListingOrManifestRead() {
    // given
    final var log = new Log();
    log.snapshot(ROOT, 1, 2);
    log.snapshot(ROOT, 2, 4);
    final var before = log.keys();
    log.wrap(
        new ForwardingObjectStore(log.store) {
          @Override
          public List<StoredObject> list(
              final String prefix, final String cursor, final int limit) {
            if (cursor == null && prefix.equals(LOG_ID.segmentsPrefix(ROOT))) {
              throw new IllegalStateException("list failed");
            }
            return super.list(prefix, cursor, limit);
          }
        });

    // when / then
    assertThatThrownBy(log::sweep).hasMessage("list failed");
    assertThat(log.keys()).isEqualTo(before);
    log.wrap(log.store);
    when(log.backups.list(any()))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("backup list failed")))
        .thenReturn(CompletableFuture.completedFuture(List.of()));
    assertThatThrownBy(log::sweep).hasRootCauseMessage("backup list failed");
    assertThat(log.keys()).isEqualTo(before);
    log.store.put(LOG_ID.snapshotManifestKey(id(3)), new byte[0]);
    assertThatThrownBy(log::sweep).hasMessageContaining("Failed to parse snapshot manifest");
    assertThat(log.keys()).containsAll(before);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldRejectOversizedManifestsBeforeDeletingAnything(final boolean history) {
    // given: truncating at the limit instead of reading the extra byte would yield valid JSON
    final var log = new Log();
    log.snapshot(ROOT, 1, 2);
    log.snapshot(ROOT, 2, 4);
    final var before = log.keys();
    final var oversized =
        history ? LOG_ID.historyManifestKey(ROOT) : LOG_ID.snapshotManifestKey(id(2));
    log.wrap(
        new ForwardingObjectStore(log.store) {
          @Override
          public Optional<byte[]> get(final String key) {
            throw new AssertionError("Unbounded manifest read: " + key);
          }

          @Override
          public Optional<byte[]> getRange(final String key, final long offset, final int length) {
            assertThat(offset).isZero();
            assertThat(length).isEqualTo(ManifestCodec.MAX_JSON_BYTES + 1);
            final var content = super.getRange(key, offset, length);
            if (!key.equals(oversized)) {
              return content;
            }
            final var json = content.orElseThrow();
            final var padded = Arrays.copyOf(json, length);
            Arrays.fill(padded, json.length, length, (byte) ' ');
            return Optional.of(padded);
          }
        });

    // when / then
    assertThatThrownBy(log::sweep)
        .hasRootCauseMessage(
            (history ? "HistoryManifest" : "SnapshotManifest")
                + " exceeds maximum size: "
                + (ManifestCodec.MAX_JSON_BYTES + 1));
    assertThat(log.keys()).isEqualTo(before);
  }

  @Test
  void shouldRejectInvalidFileKeysEvenOnTheNewestSnapshot() {
    // given: a corrupt snapshot must not serve as proof that an older one is obsolete
    final var log = new Log();
    log.snapshot(ROOT, 1, 2);
    final var invalid =
        new SnapshotManifest(
            id(2),
            2,
            1,
            4,
            4,
            4,
            4,
            Optional.of(ROOT),
            START,
            List.of(new SnapshotManifest.FileEntry("invalid\0name", 0)));
    log.store.put(LOG_ID.snapshotManifestKey(id(2)), invalid.toJson());
    final var before = log.keys();

    // when / then
    assertThatThrownBy(log::sweep).isInstanceOf(IllegalArgumentException.class);
    assertThat(log.keys()).isEqualTo(before);
  }

  @Test
  void shouldKeepAllDataOnPartialManifestBatchFailureAndRecoverNextPass() {
    // given
    final var log = new Log();
    final var first = log.snapshot(ROOT, 1, 2);
    final var second = log.snapshot(ROOT, 2, 4);
    final var anchor = log.snapshot(ROOT, 3, 6);
    final var before = new HashSet<>(log.keys());
    final var removed = LOG_ID.snapshotManifestKey(first.snapshotId());
    log.wrap(
        new ForwardingObjectStore(log.store) {
          @Override
          public void delete(final Collection<String> keys) {
            assertThat(keys)
                .containsExactlyInAnyOrder(
                    removed, LOG_ID.snapshotManifestKey(second.snapshotId()));
            super.delete(removed);
            throw new IllegalStateException("partial delete");
          }
        });

    // when / then
    assertThatThrownBy(log::sweep).hasMessage("partial delete");
    before.remove(removed);
    assertThat(log.keys()).containsExactlyInAnyOrderElementsOf(before);
    log.wrap(log.store);
    assertThat(log.sweep()).isEqualTo(new RetentionSweep.Result(0, 1, 1, 0, List.of()));
    assertThat(log.keys())
        .containsExactlyInAnyOrder(
            LOG_ID.historyManifestKey(ROOT),
            LOG_ID.snapshotManifestKey(anchor.snapshotId()),
            LOG_ID.snapshotPrefix(anchor.snapshotId()) + SST);
  }

  @Test
  void shouldAbortBeforeAnyDeleteIfPublicationCheckFails() {
    // given
    final var log = new Log();
    log.snapshot(ROOT, 1, 2);
    log.snapshot(ROOT, 2, 4);
    log.store.put(LOG_ID.snapshotPrefix(id(3)) + SST, new byte[0]);
    final var before = log.keys();
    log.wrap(
        new ForwardingObjectStore(log.store) {
          @Override
          public Optional<StoredObject> head(final String key) {
            if (key.equals(LOG_ID.snapshotManifestKey(id(3)))) {
              throw new IllegalStateException("head failed");
            }
            return super.head(key);
          }
        });

    // when / then
    assertThatThrownBy(log::sweep).hasMessage("head failed");
    assertThat(log.keys()).isEqualTo(before);
  }

  @Test
  void shouldNotCountTheAbandonedTailOfAParentAsCoverageOnAReferencedFork() {
    // given: the parent object straddles the fork and holds the same positions as the missing child
    final var log = new Log();
    final var fork = new UUID(1, 1);
    final var active = new UUID(1, 2);
    log.history(HistoryManifest.fork(fork, 1, ROOT, 2, 4, START));
    log.history(HistoryManifest.root(active, 1, START.plusSeconds(1)));
    final var snapshot = log.snapshot(ROOT, 1, 2);
    log.snapshot(active, 5, 10);
    put(log.store, ROOT, List.of(entry(2, 3, 2, 1, 8), entry(3, 5, 2, 1, 8)));
    log.backup(Optional.of(fork), Optional.of(snapshot.snapshotId()), 6, 3, COMPLETED);
    // The same object does cover the checkpoint exactly at the fork.
    log.backup(Optional.of(fork), Optional.of(snapshot.snapshotId()), 4, 3, COMPLETED);

    // when / then
    assertThat(log.sweep().brokenBackups()).containsExactly(log.statuses.getFirst().id());
    final var child = log.segment(fork, 3);
    assertThat(log.sweep().brokenBackups()).isEmpty();
    assertThat(log.keys())
        .contains(
            child,
            LOG_ID.historyManifestKey(ROOT),
            LOG_ID.historyManifestKey(fork),
            LOG_ID.snapshotManifestKey(snapshot.snapshotId()));
    log.statuses.clear();
    final var deletes = log.trackDeletes();
    assertThat(log.sweep().histories()).isEqualTo(2);
    assertThat(deletes)
        .containsSubsequence(
            List.of(LOG_ID.historyManifestKey(fork)), List.of(LOG_ID.historyManifestKey(ROOT)));
    assertThat(log.keys())
        .doesNotContain(child, LOG_ID.historyManifestKey(ROOT), LOG_ID.historyManifestKey(fork));
  }

  @ParameterizedTest
  @CsvSource({"3, 6, 5", "3, 6, 6", "2, 3, 5"})
  void shouldKeepParentRecordsAdvertisedByAnOverlappingChildTail(
      final int forkIndex, final int forkPosition, final int last) {
    // given: a child object covers parent entries too. It may follow a shorter tail object.
    final var log = new Log();
    final var fork = new UUID(1, 1);
    log.history(HistoryManifest.fork(fork, 1, ROOT, forkIndex, forkPosition, START));
    final var entries =
        List.of(
            entry(1, 1, 2, 1, 8),
            entry(2, 3, 1, 1, 8),
            entry(3, 4, 3, 1, 8),
            entry(4, 7, 2, 1, 8),
            entry(5, 9, 2, 1, 8),
            entry(6, 11, 2, 1, 8));
    final var obsolete = log.segment(ROOT, 1);
    put(log.store, ROOT, entries.subList(1, forkIndex));
    // An older overlap ending at the snapshot cannot advertise its first position.
    put(log.store, fork, entries.subList(0, 4));
    if (last == 6) {
      final var first = log.segment(fork, 5);
      // Push the wider overlap onto another listing page.
      for (int i = 0; i < 1000; i++) {
        log.store.put(first + ".unknown-" + i, new byte[0]);
      }
    }
    put(log.store, fork, entries.subList(1, last));
    final var snapshot = log.snapshot(fork, 4, 8);
    // A corrupt sibling cannot advertise a position during preparation.
    log.store.put(BackupSegmentKey.random(LOG_ID, fork, last).key(), new byte[0]);

    // when: no backup has been prepared yet
    log.sweep();

    // then: preparation uses the raw child objects, but restore rewinds through the lineage
    final var reader = new BackupLogView(log.store);
    final var tail =
        reader.segmentsCovering(LOG_ID, fork, snapshot.index() + 1, last).orElseThrow();
    final long advertised =
        tail.stream()
            .mapToLong(segment -> segment.footer().positions().orElseThrow().first())
            .min()
            .orElseThrow();
    assertThat(advertised).isEqualTo(3);
    final long from =
        reader.streamStartTowardPosition(LOG_ID, fork, advertised, snapshot.index() + 1);
    final var restored = new ArrayList<Long>();
    reader.streamUntilPosition(LOG_ID, fork, from, last * 2, e -> restored.add(e.index()));
    assertThat(restored)
        .containsExactlyElementsOf(LongStream.rangeClosed(2, last).boxed().toList());
    assertThat(log.keys()).doesNotContain(obsolete);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldKeepTheForkOverlapComparedDuringLegacyRestore(final boolean forkAgain) {
    // given: the legacy journal ends at index 5, position 4. Restore compares indices 3–5.
    final var log = new Log();
    final var firstFork = new UUID(1, 1);
    log.history(HistoryManifest.fork(firstFork, 1, ROOT, 2, 2, START));
    final var fork = forkAgain ? new UUID(1, 2) : firstFork;
    if (forkAgain) {
      log.history(HistoryManifest.fork(fork, 1, firstFork, 3, 3, START));
    }
    final var obsolete = put(log.store, ROOT, List.of(entry(2, 1, 2, 1, 8)));
    put(log.store, firstFork, List.of(entry(3, 3, 1, 1, 8)));
    put(log.store, fork, List.of(entry(4, -1, 0, 1, 8)));
    put(log.store, fork, List.of(entry(5, 4, 1, 1, 8)));
    put(log.store, fork, List.of(entry(6, 5, 8, 1, 8)));
    log.segment(fork, 7);
    final var snapshot = log.snapshot(fork, 6, 12);
    log.backup(Optional.empty(), Optional.empty(), 4, 1, COMPLETED);
    log.backup(Optional.of(fork), Optional.of(snapshot.snapshotId()), 14, 13, COMPLETED);

    // when
    final var result = log.sweep();

    // then
    assertThat(result.brokenBackups()).isEmpty();
    final var compared = new ArrayList<Long>();
    new BackupLogView(log.store).streamIndexRange(LOG_ID, fork, 3, 5, e -> compared.add(e.index()));
    assertThat(compared).containsExactly(3L, 4L, 5L);
    assertThat(log.keys()).doesNotContain(obsolete);
  }

  @Test
  void shouldKeepRecordlessEntriesAfterTheLegacyCheckpointInTheSameSegment() {
    // given: the legacy journal ends at index 2, position 4. Position 5 is at index 4.
    final var log = new Log();
    final var obsolete = log.segment(ROOT, 1);
    put(log.store, ROOT, List.of(entry(2, 3, 2, 1, 8), entry(3, -1, 0, 1, 8)));
    put(log.store, ROOT, List.of(entry(4, 5, 4, 1, 8)));
    log.segment(ROOT, 5);
    final var snapshot = log.snapshot(ROOT, 4, 8);
    log.backup(Optional.empty(), Optional.empty(), 4, 1, COMPLETED);
    log.backup(Optional.of(ROOT), Optional.of(snapshot.snapshotId()), 10, 9, COMPLETED);

    // when
    final var result = log.sweep();

    // then
    assertThat(result.brokenBackups()).isEmpty();
    assertThat(log.keys()).doesNotContain(obsolete);
    final var restored = new ArrayList<Long>();
    new BackupLogView(log.store)
        .streamUntilPosition(LOG_ID, ROOT, 3, 10, e -> restored.add(e.index()));
    assertThat(restored).containsExactly(3L, 4L, 5L);
  }

  @Test
  void shouldKeepFreshSegmentsAndStopAtTheFirstNeededIndex() {
    // given
    final var log = new Log();
    log.snapshot(ROOT, 3, 6);
    final var unknown = LOG_ID.segmentsPrefix(ROOT) + "!unknown.seg";
    log.store.put(unknown, new byte[0]);
    final var stale = log.segment(ROOT, 1);
    final var advertised = log.segment(ROOT, 3);
    final var required = log.segment(ROOT, 4);
    final var later = log.segment(ROOT, 5);
    log.wrap(
        new ForwardingObjectStore(log.store) {
          @Override
          public Optional<byte[]> getRange(final String key, final long offset, final int length) {
            assertThat(key).isNotEqualTo(later);
            return super.getRange(key, offset, length);
          }
        });
    log.now = START.plusSeconds(1);
    final var recent = log.segment(ROOT, 2);

    // when
    log.sweep();

    // then
    assertThat(log.keys()).contains(unknown, recent, required).doesNotContain(stale);
    log.sweep(GRACE, log.now.plus(GRACE));
    assertThat(log.keys()).contains(advertised, required, later).doesNotContain(recent);
  }

  @Test
  void shouldProtectAllHistoriesUntilPreparationIdentifiesTheFork() {
    // given
    final var log = new Log();
    final var fork = new UUID(1, 1);
    log.history(HistoryManifest.fork(fork, 1, ROOT, 1, 2, START));
    log.history(HistoryManifest.root(new UUID(2, 1), 1, START.plusSeconds(1)));
    log.segment(ROOT, 1);
    log.segment(fork, 2);
    log.backup(Optional.empty(), Optional.empty(), 6, 1, IN_PROGRESS);
    final var before = log.keys();

    // when / then
    log.sweep();
    assertThat(log.keys()).isEqualTo(before);
  }

  @Test
  void shouldNotTrimFromAnAncestorSnapshotUnavailableToTheCoordinator() {
    // given
    final var log = new Log();
    final var child = new UUID(1, 1);
    log.history(HistoryManifest.fork(child, 1, ROOT, 1, 2, START));
    log.segment(child, 2);
    log.snapshot(ROOT, 1, 2);
    final var first = log.segment(ROOT, 1);

    // when / then
    log.sweep();
    assertThat(log.keys()).contains(first);
  }

  @Test
  void shouldKeepTheLogFromPositionOneForAnExporterAtZero() {
    // given
    final var log = new Log();
    log.snapshot(ROOT, 4, 0);
    for (int i = 1; i <= 5; i++) {
      log.segment(ROOT, i);
    }

    // when / then
    assertThat(log.sweep().segments()).isZero();
  }

  @Test
  void shouldKeepInitialRecordlessEntriesForAnExporterAtZero() {
    // given: position 1 starts after the first Raft entry
    final var log = new Log();
    put(log.store, ROOT, List.of(entry(1, -1, 0, 1, 8)));
    put(log.store, ROOT, List.of(entry(2, 1, 4, 1, 8)));
    log.snapshot(ROOT, 2, 0);
    log.segment(ROOT, 3);

    // when / then
    assertThat(log.sweep().segments()).isZero();
  }

  @Test
  void shouldKeepReplayAndExporterLogForALateLowerIndexUpload() {
    // given
    final var log = new Log();
    log.snapshot(ROOT, 4, 8);
    final var advertised = log.segment(ROOT, 1);
    final var exporter = log.segment(ROOT, 2);
    final var replay = log.segment(ROOT, 3);
    log.segment(ROOT, 4);
    log.segment(ROOT, 5);
    log.now = START.plus(GRACE);
    log.snapshot(ROOT, 2, 2);

    // when / then
    log.sweep();
    assertThat(log.keys()).contains(advertised, exporter, replay);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldSkipAnExpiredUploadRetriedAfterInventory(final boolean completed) {
    // given
    final var log = new Log();
    final var file = LOG_ID.snapshotPrefix(id(1)) + SST;
    log.store.put(file, new byte[0]);
    log.now = START.plus(GRACE);
    log.wrap(
        new ForwardingObjectStore(log.store) {
          @Override
          public List<StoredObject> list(
              final String prefix, final String cursor, final int limit) {
            final var page = super.list(prefix, cursor, limit);
            if (prefix.equals(LOG_ID.snapshotDataPrefix())) {
              if (completed) {
                log.snapshot(ROOT, 1, 2);
              } else {
                log.store.put(file, new byte[0]);
              }
            }
            return page;
          }
        });

    // when / then
    assertThat(log.sweep().incompleteUploads()).isZero();
    assertThat(log.keys()).contains(file);
    if (completed) {
      assertThat(log.keys()).contains(LOG_ID.snapshotManifestKey(id(1)));
    }
  }

  @Test
  void shouldCheckForPublicationAfterRecheckingAgedDataFiles() {
    // given: the upload publishes just its manifest while the data prefix is being rechecked
    final var log = new Log();
    final var snapshot = log.snapshot(ROOT, 1, 2);
    final var marker = LOG_ID.snapshotManifestKey(snapshot.snapshotId());
    final var otherUpload = LOG_ID.snapshotPrefix(id(2)) + SST;
    log.store.put(otherUpload, new byte[0]);
    log.store.delete(marker);
    log.now = START.plus(GRACE);
    log.wrap(
        new ForwardingObjectStore(log.store) {
          @Override
          public List<StoredObject> list(
              final String prefix, final String cursor, final int limit) {
            final var page = super.list(prefix, cursor, limit);
            if (prefix.equals(LOG_ID.snapshotPrefix(snapshot.snapshotId()))) {
              log.store.put(marker, snapshot.toJson());
            }
            return page;
          }
        });

    // when / then
    assertThat(log.sweep().incompleteUploads()).isZero();
    assertThat(log.keys())
        .contains(otherUpload)
        .containsAll(SnapshotArchive.objectKeys(LOG_ID, snapshot));
  }

  @Test
  void shouldReclaimOnlyAbandonedSnapshotFiles() {
    // given
    final var log = new Log();
    final var pending = LOG_ID.snapshotPrefix(id(1)) + SST;
    log.store.put(pending, new byte[0]);
    log.backup(Optional.of(ROOT), Optional.of(id(1)), 6, 3, IN_PROGRESS);
    for (final var id : List.of(id(2) + "-a0f90abc", id(3) + "-0")) {
      for (final var file :
          List.of(
              id + ".checksum",
              "MANIFEST-000001",
              "OPTIONS-000123",
              "000001.blob",
              "000123.log",
              "CURRENT",
              "IDENTITY",
              "zeebe.metadata")) {
        log.store.put(LOG_ID.snapshotPrefix(id) + file, new byte[0]);
      }
    }

    // when / then
    assertThat(log.sweep().incompleteUploads()).isEqualTo(2);
    assertThat(log.keys()).containsExactlyInAnyOrder(LOG_ID.historyManifestKey(ROOT), pending);
  }

  @Test
  void shouldAbortIfAListedCanonicalManifestDisappears() {
    // given
    final var log = new Log();
    log.snapshot(ROOT, 1, 2);
    log.wrap(
        new ForwardingObjectStore(log.store) {
          @Override
          public Optional<byte[]> getRange(final String key, final long offset, final int length) {
            return key.equals(LOG_ID.snapshotManifestKey(id(1)))
                ? Optional.empty()
                : super.getRange(key, offset, length);
          }
        });

    // when / then
    assertThatThrownBy(log::sweep).hasMessageContaining("Snapshot manifest disappeared");
  }

  @Test
  void shouldFenceReusedUploadKeysAndProtectLaterDecisionsWithAnEmptyProjection() {
    // given: the only published backup has been deleted. A newer snapshot alone grants nothing.
    final var log = new Log();
    LongStream.rangeClosed(1, 8).forEach(i -> log.segment(ROOT, i));
    log.snapshot(ROOT, 4, 8);
    log.snapshot(ROOT, 7, 14);
    final var abandoned = LOG_ID.snapshotPrefix(id(3)) + SST;
    final var sameIndex = LOG_ID.snapshotPrefix("4-1-8-7-0") + SST;
    final var eligible = LOG_ID.snapshotPrefix(id(5)) + SST;
    log.store.put(abandoned, new byte[0]);
    log.store.put(sameIndex, new byte[0]);
    log.store.put(eligible, new byte[0]);
    final var catalog = new InMemoryCatalog(LOG_ID, ROOT);
    catalog.confirm(100, BackupCatalogTest.proposal(1, 4, 3));
    catalog.delete(110, 1);
    final var sweep =
        new RetentionSweep(log.backups, GRACE, InstantSource.fixed(START.plus(GRACE)));
    final var plan = sweep.plan(catalog.projection());
    assertThat(log.keys()).contains(abandoned, sameIndex, eligible);

    // when: the lower and higher uploads finish after the sweep's final inventory check
    log.snapshot(ROOT, 3, 6);
    log.snapshot(ROOT, 5, 10);
    assertThatThrownBy(() -> catalog.confirm(120, BackupCatalogTest.proposal(2, 3, 3)))
        .hasMessageContaining("Regressing");
    catalog.confirm(121, BackupCatalogTest.proposal(2, 5, 5));
    plan.batches().forEach(log.store::delete);

    // then
    assertThat(log.keys())
        .contains(sameIndex, eligible, LOG_ID.snapshotManifestKey(id(4)))
        .doesNotContain(abandoned);
    assertThat(plan.result()).isEqualTo(new RetentionSweep.Result(2, 0, 1, 0, List.of()));
    assertThat(sweep.plan(catalog.projection()).result().brokenBackups()).isEmpty();
  }

  @Test
  void shouldKeepLocalizedSnapshotIdentitiesWhenPlanningCatalogRetention() {
    // given: a partition whose leaders used different formatting locales
    final var log = new Log();
    LongStream.rangeClosed(1, 8).forEach(i -> log.segment(ROOT, i));
    final var localized = "٤-١-٨-٨-٠-a5";
    log.snapshot(ROOT, 4, 8, localized);
    log.snapshot(ROOT, 5, 10);
    final var descriptor = log.backup(Optional.of(ROOT), Optional.of(localized), 11, 8, COMPLETED);
    final var first =
        new BackupCatalog.Entry(100, new BackupIdentifierImpl(0, 1, 1), descriptor, 4, 4);
    final var second = BackupCatalog.Entry.from(110, BackupCatalogTest.proposal(2, 5, 5));
    final var catalog = new BackupCatalog(LOG_ID, ROOT).confirm(first).confirm(second);
    final var sweep =
        new RetentionSweep(log.backups, GRACE, InstantSource.fixed(START.plus(GRACE)));

    // when
    final var plan = sweep.plan(catalog.projection(List.of(first, second)));

    // then
    assertThat(plan.result().brokenBackups()).isEmpty();
    assertThat(plan.batches())
        .flatExtracting(batch -> batch)
        .doesNotContain(
            LOG_ID.snapshotManifestKey(localized), LOG_ID.snapshotPrefix(localized) + SST);
  }

  @Test
  void shouldOnlyReclaimCanonicalLocalizedPartialUploads() {
    // given
    final var log = new Log();
    final var id = "٣-١-٦-٦-٠";
    final var abandoned = LOG_ID.snapshotPrefix(id) + SST;
    final var foreign =
        List.of(
            LOG_ID.snapshotDataPrefix() + id + "/" + SST,
            LOG_ID.snapshotDataPrefix() + "%33-1-6-6-0/" + SST,
            LOG_ID.snapshotPrefix("٣-1-٦-٦-٠") + SST,
            LOG_ID.snapshotPrefix(id) + "unknown.bin",
            LOG_ID.snapshotPrefix(id) + "nested/" + SST);
    log.store.put(abandoned, new byte[0]);
    foreign.forEach(key -> log.store.put(key, new byte[0]));

    // when
    final var result = log.sweep();

    // then
    assertThat(result.incompleteUploads()).isOne();
    assertThat(log.keys()).containsAll(foreign).doesNotContain(abandoned);
  }

  @Test
  void shouldProtectAnOlderLiveBackupWithoutRollingBackTheLastDecision() {
    // given
    final var log = new Log();
    LongStream.rangeClosed(1, 8).forEach(i -> log.segment(ROOT, i));
    log.snapshot(ROOT, 3, 6);
    log.snapshot(ROOT, 4, 8);
    log.snapshot(ROOT, 5, 10);
    final var partition = new CatalogFixture(log.store, LOG_ID, ROOT);
    partition.confirm(100, BackupCatalogTest.proposal(1, 3, 3)).run();
    partition.confirm(110, BackupCatalogTest.proposal(2, 5, 5)).run();

    // when
    partition.delete(120, 2).run();
    final var result = new CatalogFixture(log.store, LOG_ID, ROOT).sweep(log.backups);

    // then: the live backup protects index 3 and the deleted confirmation still protects 5
    assertThat(result).isEqualTo(new RetentionSweep.Result(2, 1, 0, 0, List.of()));
    assertThat(log.keys())
        .contains(LOG_ID.snapshotManifestKey(id(3)), LOG_ID.snapshotManifestKey(id(5)))
        .doesNotContain(LOG_ID.snapshotManifestKey(id(4)));
    assertThatThrownBy(() -> partition.confirm(130, BackupCatalogTest.proposal(3, 4, 4)))
        .hasMessageContaining("Regressing");
  }

  @Test
  void shouldNotPlanCatalogRetentionAcrossHistories() {
    // given
    final var log = new Log();
    log.history(HistoryManifest.root(new UUID(0, 2), 1, START));
    final var catalog = new InMemoryCatalog(LOG_ID, ROOT);
    catalog.confirm(100, BackupCatalogTest.proposal(1, 4, 3));
    final var sweep =
        new RetentionSweep(log.backups, GRACE, InstantSource.fixed(START.plus(GRACE)));

    // when / then
    assertThatThrownBy(() -> sweep.plan(catalog.projection()))
        .hasMessageContaining("single streaming root");
  }

  @Test
  void shouldRejectUnsafeGrace() {
    final var log = new Log();
    assertThatThrownBy(() -> log.sweep(GRACE.minusMillis(1), START))
        .isInstanceOf(IllegalArgumentException.class);
  }

  private static String id(final long index) {
    return index + "-1-" + (2 * index) + "-" + (2 * index) + "-0";
  }

  private static final class Log {
    private Instant now = START;
    private final Clock clock = mock(Clock.class);
    private final InMemoryObjectStore store = new InMemoryObjectStore(clock);
    private final BackupStore backups = mock(BackupStore.class);
    private final List<BackupStatus> statuses = new ArrayList<>();

    Log() {
      when(clock.instant()).thenAnswer(ignored -> now);
      wrap(store);
      when(backups.list(any()))
          .thenAnswer(ignored -> CompletableFuture.completedFuture(List.copyOf(statuses)));
      history(HistoryManifest.root(ROOT, 1, START));
    }

    void wrap(final ObjectStore objects) {
      when(backups.objectStore()).thenReturn(objects);
    }

    List<List<String>> trackDeletes() {
      final var deletes = new ArrayList<List<String>>();
      wrap(
          new ForwardingObjectStore(store) {
            @Override
            public void delete(final Collection<String> keys) {
              final var batch = List.copyOf(keys).reversed();
              deletes.add(batch);
              super.delete(batch);
            }
          });
      return deletes;
    }

    void history(final HistoryManifest history) {
      store.put(LOG_ID.historyManifestKey(history.historyId()), history.toJson());
    }

    String segment(final UUID history, final long index) {
      return put(store, history, List.of(entry(index, index * 2 - 1, 2, 1, 8)));
    }

    SnapshotManifest snapshot(final UUID history, final long index, final long exported) {
      return snapshot(history, index, exported, id(index));
    }

    SnapshotManifest snapshot(
        final UUID history, final long index, final long exported, final String snapshotId) {
      final var s =
          new SnapshotManifest(
              snapshotId,
              index,
              1,
              2 * index,
              exported,
              2 * index,
              2 * index,
              Optional.of(history),
              now,
              List.of(new SnapshotManifest.FileEntry(SST, 0)));
      store.put(LOG_ID.snapshotPrefix(s.snapshotId()) + SST, new byte[0]);
      store.put(LOG_ID.snapshotManifestKey(s.snapshotId()), s.toJson());
      return s;
    }

    BackupDescriptorImpl backup(
        final Optional<UUID> history,
        final Optional<String> snapshot,
        final long checkpoint,
        final long first,
        final BackupStatusCode code) {
      final var descriptor =
          new BackupDescriptorImpl(
              snapshot,
              OptionalLong.of(first),
              checkpoint,
              1,
              "8.11",
              START,
              CheckpointType.MANUAL_BACKUP,
              history,
              history.map(h -> LOG_ID.clusterId()),
              history.map(h -> LOG_ID.tenantId()));
      statuses.add(
          new BackupStatusImpl(
              new BackupIdentifierImpl(0, 1, checkpoint),
              Optional.of(descriptor),
              code,
              Optional.empty(),
              Optional.of(now),
              Optional.of(now)));
      return descriptor;
    }

    List<Long> replayPublishedBackup() {
      final var descriptor = statuses.getFirst().descriptor().orElseThrow();
      final var history = descriptor.historyId().orElseThrow();
      final var snapshot =
          new SnapshotArchive(store)
              .getManifest(LOG_ID, descriptor.snapshotId().orElseThrow())
              .orElseThrow();
      final var reader = new BackupLogView(store);
      final var from =
          reader.streamStartTowardPosition(
              LOG_ID, history, descriptor.firstLogPosition().orElseThrow(), snapshot.index() + 1);
      final var restored = new ArrayList<Long>();
      reader.streamUntilPosition(
          LOG_ID, history, from, descriptor.checkpointPosition(), e -> restored.add(e.index()));
      return restored;
    }

    List<String> keys() {
      return store.list("", null, 10000).stream().map(StoredObject::key).toList();
    }

    RetentionSweep.Result sweep() {
      return sweep(GRACE, START.plus(GRACE));
    }

    RetentionSweep.Result sweep(final Duration grace, final Instant at) {
      return new RetentionSweep(backups, grace, InstantSource.fixed(at)).sweep(LOG_ID);
    }
  }
}
