/*
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.atomix.raft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import io.atomix.cluster.MemberId;
import io.atomix.raft.protocol.InstallRequest;
import io.atomix.raft.protocol.TestRaftServerProtocol;
import io.camunda.zeebe.snapshots.PersistedSnapshot;
import io.camunda.zeebe.test.util.junit.SlowTest;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.experimental.categories.Category;

@Category(SlowTest.class)
public class RaftReplicationLagTest {

  @Rule public RaftRule raftRule = RaftRule.withBootstrappedNodes(3);
  private RaftServer leader;
  private RaftServer follower;
  private TestRaftServerProtocol leaderProtocol;

  @Before
  public void setup() {
    leader = raftRule.getLeader().orElseThrow();
    leaderProtocol = (TestRaftServerProtocol) leader.getContext().getProtocol();
  }

  @Test
  public void shouldSeedThenDrainSnapshotReplicationLagWhileInstalling() throws Throwable {
    // given
    final int numberOfChunks = 10;
    final var snapshot = disconnectFollowerAndTakeSnapshot(numberOfChunks);
    final long totalSnapshotSize = snapshot.getTotalSizeInBytes();
    final var followerId = MemberId.from(follower.name());

    final List<Long> observedLag = new CopyOnWriteArrayList<>();
    leaderProtocol.interceptRequest(
        InstallRequest.class,
        request -> {
          final var member = leader.getContext().getCluster().getMemberContext(followerId);
          if (member != null) {
            observedLag.add(member.getSnapshotReplicationLag());
          }
        });

    // when
    reconnectFollowerAndAwaitSnapshot();

    // then
    assertThat(observedLag).isNotEmpty();
    assertThat(observedLag.get(0))
        .describedAs("lag is seeded with the full snapshot size before the first chunk is sent")
        .isEqualTo(totalSnapshotSize);
    assertThat(observedLag)
        .describedAs("lag only ever decreases while the install progresses")
        .isSortedAccordingTo(Comparator.reverseOrder());
    assertThat(observedLag.stream().distinct().count())
        .describedAs("lag drains incrementally, one acknowledged chunk at a time")
        .isGreaterThan(2);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(snapshotReplicationLag(followerId))
                    .describedAs("lag is zeroed once the install completes")
                    .isZero());
  }

  @Test
  public void shouldTrackLogReplicationLagWhileFollowerCatchesUp() throws Throwable {
    // given
    follower = raftRule.getFollower().orElseThrow();
    final var followerId = MemberId.from(follower.name());
    raftRule.partition(follower);

    // when
    raftRule.appendEntries(5);

    // then
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(logReplicationLag(followerId))
                    .describedAs("log lag accrues while the follower is unreachable")
                    .isPositive());

    // when
    raftRule.reconnect(follower);

    // then
    final var registry = leader.getContext().getMeterRegistry();
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              final var member = leader.getContext().getCluster().getMemberContext(followerId);
              assertThat(member.getLogReplicationLag())
                  .describedAs("log lag drains once the follower catches up")
                  .isZero();
              assertThat(member.getReplicationLagBytes())
                  .describedAs("total lag drains to zero with no snapshot involved")
                  .isZero();
              final var gauge = replicationLagGauge(registry, followerId);
              assertThat(gauge).describedAs("the gauge remains published").isNotNull();
              assertThat(gauge.value())
                  .describedAs("the published gauge reflects the drained log lag")
                  .isZero();
            });
  }

  @Test
  public void shouldPublishReplicationLagGaugeWhenFollowerStopsResponding() throws Throwable {
    // given
    follower = raftRule.getFollower().orElseThrow();
    final var followerId = MemberId.from(follower.name());
    final var registry = leader.getContext().getMeterRegistry();

    raftRule.appendEntries(2);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              final var gauge = replicationLagGauge(registry, followerId);
              assertThat(gauge)
                  .describedAs("the gauge is published while the follower is healthy")
                  .isNotNull();
              assertThat(gauge.value())
                  .describedAs("the gauge starts at zero once the follower is caught up")
                  .isZero();
            });

    // when
    raftRule.partition(follower);
    raftRule.appendEntries(5);

    // then
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              final var expectedLag =
                  leader
                      .getContext()
                      .getCluster()
                      .getMemberContext(followerId)
                      .getReplicationLagBytes();
              assertThat(expectedLag)
                  .describedAs("internal lag accrues while the follower is unreachable")
                  .isPositive();
              final var gauge = replicationLagGauge(registry, followerId);
              assertThat(gauge)
                  .describedAs("the gauge stays published while the follower is unreachable")
                  .isNotNull();
              assertThat(gauge.value())
                  .describedAs("the published gauge reflects accrued lag without responses")
                  .isEqualTo((double) expectedLag);
            });
  }

  @Test
  public void shouldPublishReplicationLagThroughMeterRegistry() throws Throwable {
    // given
    final int numberOfChunks = 10;
    disconnectFollowerAndTakeSnapshot(numberOfChunks);
    final var followerId = MemberId.from(follower.name());
    final var registry = leader.getContext().getMeterRegistry();

    final List<Double> observedGauge = new CopyOnWriteArrayList<>();
    final List<Double> observedInternalLag = new CopyOnWriteArrayList<>();
    leaderProtocol.interceptRequest(
        InstallRequest.class,
        request -> {
          final var member = leader.getContext().getCluster().getMemberContext(followerId);
          final var gauge = replicationLagGauge(registry, followerId);
          if (member != null && gauge != null) {
            observedGauge.add(gauge.value());
            observedInternalLag.add((double) member.getReplicationLagBytes());
          }
        });

    // when
    reconnectFollowerAndAwaitSnapshot();

    // then
    assertThat(observedGauge).isNotEmpty();
    assertThat(observedGauge)
        .describedAs("the published gauge mirrors the member's replication lag at every step")
        .containsExactlyElementsOf(observedInternalLag);
    assertThat(observedGauge)
        .describedAs("the published gauge only ever decreases while the install progresses")
        .isSortedAccordingTo(Comparator.reverseOrder());
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              final var gauge = replicationLagGauge(registry, followerId);
              assertThat(gauge).describedAs("the gauge remains published").isNotNull();
              assertThat(gauge.value())
                  .describedAs("the gauge is zeroed once replication catches up")
                  .isZero();
            });
  }

  @Test
  public void shouldExcludePreSnapshotBytesFromLogLagDuringInstall() throws Throwable {
    // given
    follower = raftRule.getFollower().orElseThrow();
    raftRule.partition(follower);
    leader.getContext().setPreferSnapshotReplicationThreshold(1);

    final var preSnapshotCommit = raftRule.appendEntries(20);
    final var snapshot = raftRule.takeSnapshot(leader, preSnapshotCommit, 10, true).orElseThrow();
    raftRule.appendEntries(2);

    final var followerId = MemberId.from(follower.name());
    final long snapshotSize = snapshot.getTotalSizeInBytes();
    final long postSnapshotBytes = bytesAfterSnapshotIndex(leader, snapshot.getIndex());

    final List<Long> logLagAtInstall = new CopyOnWriteArrayList<>();
    final List<Long> totalLagAtInstall = new CopyOnWriteArrayList<>();
    leaderProtocol.interceptRequest(
        InstallRequest.class,
        request -> {
          final var member = leader.getContext().getCluster().getMemberContext(followerId);
          if (member != null) {
            logLagAtInstall.add(member.getLogReplicationLag());
            totalLagAtInstall.add(member.getReplicationLagBytes());
          }
        });

    // when
    reconnectFollowerAndAwaitSnapshot();

    // then
    assertThat(logLagAtInstall).isNotEmpty();
    assertThat(logLagAtInstall.get(0))
        .describedAs("log lag at install start is the bytes after the snapshot, not the stale span")
        .isEqualTo(postSnapshotBytes);
    assertThat(totalLagAtInstall.get(0))
        .describedAs("total lag is the remaining snapshot plus the post-snapshot log bytes")
        .isEqualTo(snapshotSize + postSnapshotBytes);
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(
                        leader
                            .getContext()
                            .getCluster()
                            .getMemberContext(followerId)
                            .getReplicationLagBytes())
                    .describedAs("lag drains to zero once the install and log catch-up complete")
                    .isZero());
  }

  @Test
  public void shouldRemoveReplicationLagMetricOnLeadershipLoss() throws Throwable {
    // given
    final int numberOfChunks = 10;
    disconnectFollowerAndTakeSnapshot(numberOfChunks);
    final var followerId = MemberId.from(follower.name());
    final var registry = leader.getContext().getMeterRegistry();
    reconnectFollowerAndAwaitSnapshot();
    assertThat(replicationLagGauge(registry, followerId))
        .describedAs("the gauge is published while the leader tracks the follower")
        .isNotNull();

    // when
    raftRule.shutdownServer(leader);

    // then
    await()
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(replicationLagGauge(registry, followerId))
                    .describedAs("the gauge is removed when the leader steps down")
                    .isNull());
  }

  private Gauge replicationLagGauge(final MeterRegistry registry, final MemberId followerId) {
    return registry
        .find("zeebe.raft.replication.lag.bytes")
        .tag("follower", followerId.id())
        .gauge();
  }

  private long bytesAfterSnapshotIndex(final RaftServer server, final long snapshotIndex) {
    try (final var reader = server.getContext().getLog().openUncommittedReader()) {
      reader.seek(snapshotIndex + 1);
      return Math.max(0, reader.bytesUntilEnd());
    }
  }

  private long snapshotReplicationLag(final MemberId followerId) {
    return leader
        .getContext()
        .getCluster()
        .getMemberContext(followerId)
        .getSnapshotReplicationLag();
  }

  private long logReplicationLag(final MemberId followerId) {
    return leader.getContext().getCluster().getMemberContext(followerId).getLogReplicationLag();
  }

  private PersistedSnapshot disconnectFollowerAndTakeSnapshot(final int numberOfChunks)
      throws Exception {
    follower = raftRule.getFollower().orElseThrow();
    raftRule.partition(follower);

    leader.getContext().setPreferSnapshotReplicationThreshold(1);
    final var commitIndex = raftRule.appendEntries(2);

    final var snapshot =
        raftRule.takeSnapshot(leader, commitIndex, numberOfChunks, true).orElseThrow();
    raftRule.appendEntry();
    return snapshot;
  }

  private void reconnectFollowerAndAwaitSnapshot() throws InterruptedException {
    final var snapshotReceived = new CountDownLatch(1);
    raftRule
        .getPersistedSnapshotStore(follower.name())
        .addSnapshotListener(s -> snapshotReceived.countDown());
    raftRule.reconnect(follower);

    assertThat(snapshotReceived.await(30, TimeUnit.SECONDS)).isTrue();
  }
}
