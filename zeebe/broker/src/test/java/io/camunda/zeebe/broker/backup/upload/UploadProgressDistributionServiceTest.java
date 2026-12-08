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
  void shouldBroadcastAndReceiveProgressAtTermZero(
      @TempDir final Path leaderDir, @TempDir final Path followerDir) {
    // given
    final var bus = new InMemoryMessagingBus();
    final var leaderProgress = FileUploadProgress.open(leaderDir);
    final var followerProgress = FileUploadProgress.open(followerDir);
    final var leader =
        new UploadProgressDistributionService(
            PARTITION, 0L, Role.LEADER, leaderProgress, bus, INTERVAL);
    final var follower =
        new UploadProgressDistributionService(
            PARTITION, 0L, Role.FOLLOWER, followerProgress, bus, INTERVAL);
    scheduler.submitActor(follower);
    scheduler.submitActor(leader);
    scheduler.workUntilDone();

    // when
    final var first = UploadedPosition.of("hist-1", 10, 100, true);
    leaderProgress.advance(first);
    leader.broadcast(first);
    scheduler.workUntilDone();

    // then
    assertThat(followerProgress.current()).contains(first);

    leader.closeAsync();
    follower.closeAsync();
    scheduler.workUntilDone();
  }

  @Test
  void shouldBroadcastFromLeaderToFollowersAndConvergeLateJoiner(
      @TempDir final Path leaderDir, @TempDir final Path followerDir) {
    // given
    final var bus = new InMemoryMessagingBus();
    final var leaderProgress = FileUploadProgress.open(leaderDir);
    final var followerProgress = FileUploadProgress.open(followerDir);
    final var leader =
        new UploadProgressDistributionService(
            PARTITION, 3L, Role.LEADER, leaderProgress, bus, INTERVAL);
    final var follower =
        new UploadProgressDistributionService(
            PARTITION, 3L, Role.FOLLOWER, followerProgress, bus, INTERVAL);
    scheduler.submitActor(follower);
    scheduler.submitActor(leader);
    scheduler.workUntilDone();
    assertThat(bus.sentPayloads).isEmpty();
    assertThat(followerProgress.current()).isEmpty();

    // when - leader advances and broadcasts
    final var first = UploadedPosition.of("hist-1", 10, 100, true);
    leaderProgress.advance(first);
    leader.broadcast(first);
    scheduler.workUntilDone();

    // then - follower receives and persists to disk
    assertThat(followerProgress.current()).contains(first);
    assertThat(FileUploadProgress.open(followerDir).current()).contains(first);

    // when - late-joining follower arrives and periodic interval elapses
    final var lateFollowerDir = followerDir.resolve("late");
    final var lateFollowerProgress = FileUploadProgress.open(lateFollowerDir);
    final var lateFollower =
        new UploadProgressDistributionService(
            PARTITION, 3L, Role.FOLLOWER, lateFollowerProgress, bus, INTERVAL);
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
    final var follower =
        new UploadProgressDistributionService(
            PARTITION, 3L, Role.FOLLOWER, followerProgress, bus, INTERVAL);
    final var leader =
        new UploadProgressDistributionService(
            PARTITION, 3L, Role.LEADER, leaderProgress, bus, INTERVAL);

    // when - start actors without advancing the clock or calling broadcast() explicitly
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
  void shouldIgnoreMalformedStaleTermAndMismatchedHistoryBroadcasts(
      @TempDir final Path followerDir) {
    // given
    final var bus = new InMemoryMessagingBus();
    final var followerProgress = FileUploadProgress.open(followerDir);
    final var follower =
        new UploadProgressDistributionService(
            PARTITION, 5L, Role.FOLLOWER, followerProgress, bus, INTERVAL);
    scheduler.submitActor(follower);
    scheduler.workUntilDone();
    final var subject = UploadProgressDistributionService.subjectFor(PARTITION);

    // when / then - malformed payload and stale term (< 5) are ignored
    bus.broadcast(subject, ByteBuffer.wrap(new byte[] {1, 2, 3}));
    bus.broadcast(
        subject,
        new UploadProgressMessage(4L, UploadedPosition.of("hist-1", 10, 100, true)).encode());
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).isEmpty();

    // when / then - term 5 and higher term 6 are accepted
    final var p1 = UploadedPosition.of("hist-1", 10, 100, true);
    final var p2 = UploadedPosition.of("hist-1", 20, 200, false);
    bus.broadcast(subject, new UploadProgressMessage(5L, p1).encode());
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p1);
    bus.broadcast(subject, new UploadProgressMessage(6L, p2).encode());
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p2);

    // when / then - old term 5 and mismatched historyId are ignored
    bus.broadcast(
        subject,
        new UploadProgressMessage(5L, UploadedPosition.of("hist-1", 30, 300, true)).encode());
    bus.broadcast(
        subject,
        new UploadProgressMessage(6L, UploadedPosition.of("hist-other", 99, 999, true)).encode());
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p2);

    follower.closeAsync();
    scheduler.workUntilDone();
    assertThat(bus.subscribers.getOrDefault(subject, List.of())).isEmpty();
  }

  @Test
  void shouldIgnoreBroadcastCallsOnFollower() {
    // given
    final var bus = new InMemoryMessagingBus();
    final var follower =
        new UploadProgressDistributionService(
            PARTITION, 1L, Role.FOLLOWER, UploadProgress.empty(), bus, INTERVAL);
    scheduler.submitActor(follower);
    scheduler.workUntilDone();

    // when
    follower.broadcast(UploadedPosition.of("hist-1", 1, 1, true));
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
    final var follower =
        new UploadProgressDistributionService(
            PARTITION, 1L, Role.FOLLOWER, UploadProgress.empty(), bus, INTERVAL);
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
    final var liveTerm = new java.util.concurrent.atomic.AtomicLong(5L);
    final var followerProgress = FileUploadProgress.open(tempDir.resolve("live-term"));
    final var follower =
        new UploadProgressDistributionService(
            PARTITION, 5L, liveTerm::get, Role.FOLLOWER, followerProgress, bus, INTERVAL);
    scheduler.submitActor(follower);
    scheduler.workUntilDone();
    final var subject = UploadProgressDistributionService.subjectFor(PARTITION);
    final var p1 = UploadedPosition.of("hist-1", 10L, 100L, true);
    bus.broadcast(subject, new UploadProgressMessage(5L, p1).encode());
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p1);

    // when - live term advances to 6 without role transition, then stale term-5 message arrives
    liveTerm.set(6L);
    bus.broadcast(
        subject,
        new UploadProgressMessage(5L, UploadedPosition.of("hist-1", 20L, 200L, true)).encode());
    scheduler.workUntilDone();

    // then - stale term-5 message is rejected, while term-6 message is accepted
    assertThat(followerProgress.current()).contains(p1);
    final var p2 = UploadedPosition.of("hist-1", 20L, 200L, true);
    bus.broadcast(subject, new UploadProgressMessage(6L, p2).encode());
    scheduler.workUntilDone();
    assertThat(followerProgress.current()).contains(p2);

    follower.closeAsync();
    scheduler.workUntilDone();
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
