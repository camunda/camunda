/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import static io.camunda.zeebe.clusterbehavior.gossip.ClusterBehaviorGossipKeys.VIEW;
import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.cluster.gossip.testkit.InMemoryGossipCluster;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewFile;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewTracker;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.util.SemanticVersion;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

final class LocalViewGossipTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);
  private static final ClusterBehavior SUPPORTED = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2);
  private static final MemberId BROKER = MemberId.from(0);
  private static final MemberId PEER = MemberId.from(1);

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  @TempDir private Path directory;

  private final InMemoryGossipCluster cluster = new InMemoryGossipCluster();
  private final ClusterGossiper broker = cluster.addMember(BROKER);
  private final ClusterGossiper peer = cluster.addMember(PEER);

  @Test
  void shouldPublishTheViewFromDiskOnStart() throws IOException {
    // given
    new LocalViewFile(directory).write(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    final var tracker = startTracker();

    // when
    startGossip(broker, tracker);

    // then
    assertThat(viewOfBrokerSeenByPeer()).contains(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldPublishTheViewFromDiskWhenSubmittedBeforeTheTracker() throws IOException {
    // given
    new LocalViewFile(directory).write(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));
    final var gossipStarted = scheduler.submitActor(new LocalViewGossip(broker, tracker));
    scheduler.workUntilDone();
    assertThat(gossipStarted).isNotDone();

    // when
    scheduler.submitActor(tracker);
    scheduler.workUntilDone();

    // then
    assertThat(gossipStarted).isDone();
    assertThat(viewOfBrokerSeenByPeer()).contains(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldPublishTheViewEachTimeItGrows() throws IOException {
    // given
    new LocalViewFile(directory).write(ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startTracker();
    startGossip(broker, tracker);

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    final var afterFirstGrowth = viewOfBrokerSeenByPeer();
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
    final var afterSecondGrowth = viewOfBrokerSeenByPeer();

    // then
    assertThat(afterFirstGrowth).contains(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(afterSecondGrowth).contains(ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2));
  }

  @Test
  void shouldNotPublishTheEmptyView() {
    // given a broker without a view file
    final var tracker = startTracker();

    // when
    startGossip(broker, tracker);

    // then
    assertThat(viewOfBrokerSeenByPeer()).isEmpty();
  }

  @Test
  void shouldPublishTheFirstViewOfABrokerThatStartedEmpty() {
    // given
    final var tracker = startTracker();
    startGossip(broker, tracker);

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(viewOfBrokerSeenByPeer()).contains(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldStopPublishingWhenClosed() throws IOException {
    // given
    new LocalViewFile(directory).write(ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startTracker();
    final var gossip = startGossip(broker, tracker);

    // when
    closeGossip(gossip);
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));

    // then the view published before closing stays
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(viewOfBrokerSeenByPeer()).contains(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldStopPublishingWhenClosedWhileTheViewGrows() throws IOException {
    // given a listener that the tracker calls first, and that closes the gossip
    new LocalViewFile(directory).write(ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startTracker();
    final var gossip = new AtomicReference<LocalViewGossip>();
    tracker.addListener(ignored -> gossip.get().closeAsync());
    gossip.set(startGossip(broker, tracker));

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));

    // then the tracker still called the gossip, which had been asked to close
    assertThat(viewOfBrokerSeenByPeer()).contains(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  private LocalViewTracker startTracker() {
    final var tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(directory));
    scheduler.submitActor(tracker);
    scheduler.workUntilDone();
    return tracker;
  }

  private LocalViewGossip startGossip(
      final ClusterGossiper gossiper, final LocalViewTracker tracker) {
    final var gossip = new LocalViewGossip(gossiper, tracker);
    scheduler.submitActor(gossip);
    scheduler.workUntilDone();
    return gossip;
  }

  private void closeGossip(final LocalViewGossip gossip) {
    gossip.closeAsync();
    scheduler.workUntilDone();
  }

  private void updateAndWait(final LocalViewTracker tracker, final ClusterBehavior received) {
    tracker.update(received);
    scheduler.workUntilDone();
  }

  private Optional<ClusterBehavior> viewOfBrokerSeenByPeer() {
    cluster.sync();
    return peer.get(VIEW, BROKER);
  }
}
