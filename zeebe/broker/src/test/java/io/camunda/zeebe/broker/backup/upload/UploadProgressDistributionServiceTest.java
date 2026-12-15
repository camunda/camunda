/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.raft.RaftServer.Role;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.backup.upload.FileUploadProgress;
import io.camunda.zeebe.backup.upload.UploadProgress;
import io.camunda.zeebe.backup.upload.UploadedPosition;
import io.camunda.zeebe.broker.system.partitions.PartitionMessagingService;
import io.camunda.zeebe.scheduler.clock.ControlledActorClock;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

final class UploadProgressDistributionServiceTest {

  private static final PartitionId PARTITION = new PartitionId("tenant-a", 1);
  private static final Duration INTERVAL = Duration.ofSeconds(5);

  private final ControlledActorClock clock = new ControlledActorClock();

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension(builder -> builder.setActorClock(clock));

  @Test
  void shouldScopeSubjectsByPhysicalTenantAndPartition() {
    // when
    final var subjectA = UploadProgressDistributionService.subjectFor(new PartitionId("t1", 1));
    final var subjectB = UploadProgressDistributionService.subjectFor(new PartitionId("t2", 1));
    final var subjectA2 = UploadProgressDistributionService.subjectFor(new PartitionId("t1", 2));

    // then
    assertThat(subjectA).isNotEqualTo(subjectB);
    assertThat(subjectA).isNotEqualTo(subjectA2);
  }

  @Test
  void shouldClampDistributionIntervalBetweenOneMillisecondAndDefault() {
    // when / then
    assertThat(UploadProgressDistributionService.distributionIntervalFor(Duration.ofNanos(500_000)))
        .isEqualTo(Duration.ofMillis(1));
    assertThat(UploadProgressDistributionService.distributionIntervalFor(Duration.ofMillis(1)))
        .isEqualTo(Duration.ofMillis(1));
    assertThat(UploadProgressDistributionService.distributionIntervalFor(Duration.ofSeconds(2)))
        .isEqualTo(Duration.ofSeconds(2));
    assertThat(UploadProgressDistributionService.distributionIntervalFor(Duration.ofSeconds(10)))
        .isEqualTo(Duration.ofSeconds(10));
    assertThat(UploadProgressDistributionService.distributionIntervalFor(Duration.ofMinutes(5)))
        .isEqualTo(UploadProgressDistributionService.DEFAULT_DISTRIBUTION_INTERVAL);
  }

  @Test
  void shouldBroadcastFromLeaderToFollowersAndConvergeLateJoinerAtTermZero(
      @TempDir final Path leaderDir, @TempDir final Path followerDir) {
    // given - term 0 is the first valid Raft term
    final var bus = new InMemoryMessagingBus();
    final var leaderProgress = FileUploadProgress.open(leaderDir);
    final var followerProgress = FileUploadProgress.open(followerDir);
    final var leader = newService(0L, Role.LEADER, leaderProgress, bus);
    final var follower = newService(0L, Role.FOLLOWER, followerProgress, bus);
    scheduler.submitActor(follower);
    scheduler.submitActor(leader);
    scheduler.workUntilDone();
    assertThat(bus.sentPayloads).isEmpty();
    assertThat(followerProgress.current()).isEmpty();

    // when - leader advances and broadcasts
    final var first = UploadedPosition.of("hist-1", 10, 100, true);
    leaderProgress.advance(first);
    leader.broadcastCurrent();
    scheduler.workUntilDone();

    // then - follower receives and persists to disk
    assertThat(followerProgress.current()).contains(first);
    assertThat(FileUploadProgress.open(followerDir).current()).contains(first);

    // when - late-joining follower arrives and periodic interval elapses
    final var lateFollowerDir = followerDir.resolve("late");
    final var lateFollowerProgress = FileUploadProgress.open(lateFollowerDir);
    final var lateFollower = newService(0L, Role.FOLLOWER, lateFollowerProgress, bus);
    scheduler.submitActor(lateFollower);
    scheduler.workUntilDone();
    assertThat(lateFollowerProgress.current()).isEmpty();
    clock.addTime(INTERVAL);
    scheduler.workUntilDone();

    // then - periodic re-broadcast converges late follower
    assertThat(lateFollowerProgress.current()).contains(first);
    assertThat(FileUploadProgress.open(lateFollowerDir).current()).contains(first);

    leader.closeAsync();
    follower.closeAsync();
    lateFollower.closeAsync();
    scheduler.workUntilDone();
  }

  @Test
  void shouldBroadcastExistingProgressImmediatelyOnLeaderStartAndStopAfterClose(
      @TempDir final Path leaderDir, @TempDir final Path followerDir) {
    // given - leader already has persisted progress before the actor starts
    final var bus = new InMemoryMessagingBus();
    final var leaderProgress = FileUploadProgress.open(leaderDir);
    final var existing = UploadedPosition.of("hist-1", 42, 420, true);
    assertThat(leaderProgress.advance(existing)).isTrue();
    final var followerProgress = FileUploadProgress.open(followerDir);
    final var follower = newService(3L, Role.FOLLOWER, followerProgress, bus);
    final var leader = newService(3L, Role.LEADER, leaderProgress, bus);

    // when - start actors without advancing the clock or calling broadcastCurrent() explicitly
    scheduler.submitActor(follower);
    scheduler.submitActor(leader);
    scheduler.workUntilDone();

    // then - existing progress was broadcast immediately on startup
    assertThat(bus.sentPayloads).hasSize(1);
    assertThat(followerProgress.current()).contains(existing);

    // when - close leader and advance clock past multiple distribution intervals
    leader.closeAsync();
    scheduler.workUntilDone();
    final int sentBeforeAdvance = bus.sentPayloads.size();
    clock.addTime(INTERVAL.multipliedBy(3));
    scheduler.workUntilDone();

    // then - periodic broadcast timer was cancelled on close
    assertThat(bus.sentPayloads).hasSize(sentBeforeAdvance);

    follower.closeAsync();
    scheduler.workUntilDone();
  }

  @Test
  void shouldOnlyReplicateProgressWithinTheSameBackupDestination(@TempDir final Path dir) {
    // given - one follower has switched stores during a rolling restart
    final var bus = new InMemoryMessagingBus();
    final var leader = FileUploadProgress.open(dir.resolve("leader"), "store-a");
    final var matching = FileUploadProgress.open(dir.resolve("matching"), "store-a");
    final var switched = FileUploadProgress.open(dir.resolve("switched"), "store-b");
    final var uploaded = UploadedPosition.of("hist-1", 10, 100, true);
    leader.advance(uploaded);
    final var first = newService(1L, Role.FOLLOWER, matching, bus);
    final var second = newService(1L, Role.FOLLOWER, switched, bus);
    final var sender = newService(1L, Role.LEADER, leader, bus);
    scheduler.submitActor(first);
    scheduler.submitActor(second);
    scheduler.workUntilDone();

    // when - an old broker broadcasts unbound progress, then the leader broadcasts for store A
    bus.broadcast(
        UploadProgressDistributionService.subjectFor(PARTITION), message(1L, -1L, uploaded));
    scheduler.workUntilDone();
    assertThat(matching.current()).isEmpty();
    scheduler.submitActor(sender);
    scheduler.workUntilDone();

    // then
    assertThat(matching.current()).contains(uploaded);
    assertThat(switched.current()).isEmpty();
    sender.closeAsync();
    first.closeAsync();
    second.closeAsync();
    scheduler.workUntilDone();
  }

  @Test
  void shouldIgnoreMalformedAndStaleTermBroadcasts(@TempDir final Path followerDir) {
    // given
    final var bus = new InMemoryMessagingBus();
    final var followerProgress = FileUploadProgress.open(followerDir);
    final var follower = newService(5L, Role.FOLLOWER, followerProgress, bus);
    scheduler.submitActor(follower);
    scheduler.workUntilDone();
    final var subject = UploadProgressDistributionService.subjectFor(PARTITION);

    // when / then - malformed payload and stale term (< 5) are ignored
    bus.broadcast(subject, ByteBuffer.wrap(new byte[] {1, 2, 3}));
    bus.broadcast(subject, message(4L, -1L, UploadedPosition.of("hist-1", 10, 100, true)));
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).isEmpty();

    // when / then - term 5 and higher term 6 are accepted
    final var p1 = UploadedPosition.of("hist-1", 10, 100, true);
    final var p2 = UploadedPosition.of("hist-1", 20, 200, false);
    bus.broadcast(subject, message(5L, -1L, p1));
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p1);
    bus.broadcast(subject, message(6L, -1L, p2));
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p2);

    // when / then - old term 5 is ignored, even on a new history
    bus.broadcast(subject, message(5L, -1L, UploadedPosition.of("hist-1", 30, 300, true)));
    bus.broadcast(subject, message(5L, -1L, UploadedPosition.of("hist-other", 99, 999, true)));
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p2);

    follower.closeAsync();
    scheduler.workUntilDone();
    assertThat(bus.subscribers.getOrDefault(subject, List.of())).isEmpty();
  }

  @Test
  void shouldSwitchFollowerToNewHistoryWithoutPinning(@TempDir final Path followerDir) {
    // given
    final var bus = new InMemoryMessagingBus();
    final var followerProgress = FileUploadProgress.open(followerDir);
    final var follower = newService(5L, Role.FOLLOWER, followerProgress, bus);
    scheduler.submitActor(follower);
    scheduler.workUntilDone();
    final var subject = UploadProgressDistributionService.subjectFor(PARTITION);
    bus.broadcast(subject, message(5L, -1L, UploadedPosition.of("hist-1", 50, 500, true)));
    scheduler.workUntilDone();

    // when - the leader forked a new history which restarts at a lower index
    final var forked = UploadedPosition.of("hist-2", 3, 30, false);
    bus.broadcast(subject, message(5L, -1L, forked));
    scheduler.workUntilDone();

    // then - the follower switches and keeps advancing on the new history
    assertThat(followerProgress.current()).contains(forked);
    final var next = UploadedPosition.of("hist-2", 4, 40, true);
    bus.broadcast(subject, message(6L, -1L, next));
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(next);
    assertThat(FileUploadProgress.open(followerDir).current()).contains(next);

    follower.closeAsync();
    scheduler.workUntilDone();
  }

  @Test
  void shouldResetFollowerOnHigherClearedAtPositionAndIgnoreLowerOne(
      @TempDir final Path followerDir) {
    // given
    final var bus = new InMemoryMessagingBus();
    final var followerProgress = FileUploadProgress.open(followerDir);
    final var follower = newService(5L, Role.FOLLOWER, followerProgress, bus);
    scheduler.submitActor(follower);
    scheduler.workUntilDone();
    final var subject = UploadProgressDistributionService.subjectFor(PARTITION);
    bus.broadcast(subject, message(5L, -1L, UploadedPosition.of("hist-1", 50, 500, true)));
    scheduler.workUntilDone();

    // when - the leader cleared state at 600 and re-uploads with the same history from index 1
    final var afterClear = UploadedPosition.of("hist-1", 1, 10, true);
    bus.broadcast(subject, message(5L, 600L, afterClear));
    scheduler.workUntilDone();

    // then
    assertThat(followerProgress.current()).contains(afterClear);
    assertThat(followerProgress.clearedAtPosition()).isEqualTo(600L);

    // when - a delayed pre-clear broadcast arrives
    bus.broadcast(subject, message(5L, -1L, UploadedPosition.of("hist-1", 60, 600, true)));
    scheduler.workUntilDone();

    // then - it is ignored
    assertThat(followerProgress.current()).contains(afterClear);
    final var reopened = FileUploadProgress.open(followerDir);
    assertThat(reopened.current()).contains(afterClear);
    assertThat(reopened.clearedAtPosition()).isEqualTo(600L);

    follower.closeAsync();
    scheduler.workUntilDone();
  }

  @Test
  void shouldBroadcastPersistedProgressAndClearedAtPosition(
      @TempDir final Path leaderDir, @TempDir final Path followerDir) {
    // given - the leader cleared at 700 and persisted post-clear progress
    final var bus = new InMemoryMessagingBus();
    final var leaderProgress = FileUploadProgress.open(leaderDir);
    final var followerProgress = FileUploadProgress.open(followerDir);
    final var leader = newService(2L, Role.LEADER, leaderProgress, bus);
    final var follower = newService(2L, Role.FOLLOWER, followerProgress, bus);
    scheduler.submitActor(follower);
    scheduler.submitActor(leader);
    scheduler.workUntilDone();
    leaderProgress.clearAt(700L);
    final var persisted = UploadedPosition.of("hist-1", 8, 80, true);
    leaderProgress.advance(persisted);
    // a stale update the leader did not persist
    leaderProgress.advance(UploadedPosition.of("hist-1", 7, 70, true));

    // when
    leader.broadcastCurrent();
    scheduler.workUntilDone();

    // then
    assertThat(bus.sentPayloads)
        .last()
        .satisfies(
            payload ->
                assertThat(UploadProgressMessage.decode(payload))
                    .contains(new UploadProgressMessage(2L, 700L, persisted)));
    assertThat(followerProgress.current()).contains(persisted);
    assertThat(followerProgress.clearedAtPosition()).isEqualTo(700L);

    leader.closeAsync();
    follower.closeAsync();
    scheduler.workUntilDone();
  }

  @Test
  void shouldIgnoreBroadcastCallsOnFollower(@TempDir final Path followerDir) {
    // given
    final var bus = new InMemoryMessagingBus();
    final var followerProgress = FileUploadProgress.open(followerDir);
    followerProgress.advance(UploadedPosition.of("hist-1", 1, 1, true));
    final var follower = newService(1L, Role.FOLLOWER, followerProgress, bus);
    scheduler.submitActor(follower);
    scheduler.workUntilDone();

    // when
    follower.broadcastCurrent();
    scheduler.workUntilDone();

    // then
    assertThat(bus.sentPayloads).isEmpty();
    follower.closeAsync();
    scheduler.workUntilDone();
  }

  @Test
  void shouldUnsubscribeWhenFollowerCloses() {
    // given
    final var bus = new InMemoryMessagingBus();
    final var follower = newService(1L, Role.FOLLOWER, UploadProgress.empty(), bus);
    scheduler.submitActor(follower);
    scheduler.workUntilDone();
    final var subject = UploadProgressDistributionService.subjectFor(PARTITION);
    assertThat(bus.subscribers.get(subject)).hasSize(1);

    // when
    follower.closeAsync();
    scheduler.workUntilDone();

    // then
    assertThat(bus.subscribers).doesNotContainKey(subject);
  }

  @Test
  void shouldRejectStaleTermAfterLiveTermIncreaseWithoutRoleChange(@TempDir final Path tempDir) {
    // given
    final var bus = new InMemoryMessagingBus();
    final var liveTerm = new AtomicLong(5L);
    final var followerProgress = FileUploadProgress.open(tempDir.resolve("live-term"));
    final var follower =
        new UploadProgressDistributionService(
            PARTITION, 5L, liveTerm::get, Role.FOLLOWER, followerProgress, bus, INTERVAL);
    scheduler.submitActor(follower);
    scheduler.workUntilDone();
    final var subject = UploadProgressDistributionService.subjectFor(PARTITION);
    final var p1 = UploadedPosition.of("hist-1", 10L, 100L, true);
    bus.broadcast(subject, message(5L, -1L, p1));
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p1);

    // when - live term advances to 6 without role transition, then stale term-5 message arrives
    liveTerm.set(6L);
    bus.broadcast(subject, message(5L, -1L, UploadedPosition.of("hist-1", 20L, 200L, true)));
    scheduler.workUntilDone();

    // then - stale term-5 message is rejected, while term-6 message is accepted
    assertThat(followerProgress.current()).contains(p1);
    final var p2 = UploadedPosition.of("hist-1", 20L, 200L, true);
    bus.broadcast(subject, message(6L, -1L, p2));
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p2);

    follower.closeAsync();
    scheduler.workUntilDone();
  }

  private static ByteBuffer message(
      final long term, final long clearedAtPosition, final UploadedPosition progress) {
    return new UploadProgressMessage(term, clearedAtPosition, progress).encode();
  }

  private static UploadProgressDistributionService newService(
      final long term,
      final Role role,
      final UploadProgress uploadProgress,
      final PartitionMessagingService messagingService) {
    return new UploadProgressDistributionService(
        PARTITION, term, () -> term, role, uploadProgress, messagingService, INTERVAL);
  }

  private static final class InMemoryMessagingBus implements PartitionMessagingService {
    final Map<String, List<Subscription>> subscribers = new HashMap<>();
    final List<ByteBuffer> sentPayloads = new ArrayList<>();

    @Override
    public void subscribe(
        final String subject, final Consumer<ByteBuffer> consumer, final Executor executor) {
      subscribers
          .computeIfAbsent(subject, ignored -> new ArrayList<>())
          .add(new Subscription(consumer, executor));
    }

    @Override
    public void broadcast(final String subject, final ByteBuffer payload) {
      sentPayloads.add(payload.duplicate());
      for (final var sub : List.copyOf(subscribers.getOrDefault(subject, List.of()))) {
        final var copy = payload.duplicate();
        sub.executor().execute(() -> sub.consumer().accept(copy));
      }
    }

    @Override
    public void unsubscribe(final String subject) {
      subscribers.remove(subject);
    }

    private record Subscription(Consumer<ByteBuffer> consumer, Executor executor) {}
  }
}
