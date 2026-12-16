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
import static org.assertj.core.api.InstanceOfAssertFactories.STRING;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.cluster.gossip.GossipCodec;
import io.camunda.zeebe.cluster.gossip.GossipKey;
import io.camunda.zeebe.cluster.gossip.testkit.InMemoryGossipCluster;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewFile;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewTracker;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.camunda.zeebe.util.SemanticVersion;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

// the captured logs would otherwise also hold errors logged by tests of other classes
@Isolated
final class LocalViewGossipTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);
  private static final SemanticVersion OLDER_VERSION = new SemanticVersion(8, 12, 2, null, null);
  private static final SemanticVersion NEWER_VERSION = new SemanticVersion(8, 12, 4, null, null);
  private static final ClusterBehavior SUPPORTED = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2);
  private static final MemberId BROKER = MemberId.from(0);
  private static final MemberId PEER = MemberId.from(1);
  private static final MemberId THIRD = MemberId.from(2);

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  @TempDir private Path directory;

  private final LogCapturer logs = LogCapturer.capturing(LocalViewTracker.class, Level.TRACE);
  private final List<LocalViewTracker> trackers = new ArrayList<>();
  private final InMemoryGossipCluster cluster = new InMemoryGossipCluster();
  private final ClusterGossiper broker = cluster.addMember(BROKER);
  private final ClusterGossiper peer = cluster.addMember(PEER);

  @AfterEach
  void stopCapturingLogs() {
    logs.close();
  }

  @Test
  void shouldPublishTheViewFromDiskOnStart() throws IOException {
    // given
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    final var tracker = startTracker(BROKER);

    // when
    startGossip(broker, tracker);

    // then
    assertThat(viewOfBrokerSeenByPeer()).contains(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldPublishTheViewFromDiskWhenSubmittedBeforeTheTracker() throws IOException {
    // given
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    final var tracker = new LocalViewTracker(SUPPORTED, fileOf(BROKER));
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
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startTracker(BROKER);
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
    final var tracker = startTracker(BROKER);

    // when
    startGossip(broker, tracker);

    // then
    assertThat(viewOfBrokerSeenByPeer()).isEmpty();
  }

  @Test
  void shouldPublishTheFirstViewOfABrokerThatStartedEmpty() {
    // given
    final var tracker = startTracker(BROKER);
    startGossip(broker, tracker);

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0));

    // then
    assertThat(viewOfBrokerSeenByPeer()).contains(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldStopPublishingWhenClosed() throws IOException {
    // given
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startTracker(BROKER);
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
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startTracker(BROKER);
    final var gossip = new AtomicReference<LocalViewGossip>();
    tracker.addListener(ignored -> gossip.get().closeAsync());
    gossip.set(startGossip(broker, tracker));

    // when
    updateAndWait(tracker, ClusterBehavior.ofOrdinals(VERSION, 0, 1));

    // then the tracker still called the gossip, which had been asked to close
    assertThat(viewOfBrokerSeenByPeer()).contains(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldShareAViewGivenToOneBrokerWithTheOtherTwo() {
    // given three brokers without a view
    final var brokerTracker = startBroker(BROKER, broker);
    final var peerTracker = startBroker(PEER, peer);
    final var thirdTracker = startBroker(THIRD, cluster.addMember(THIRD));
    settle();

    // when
    brokerTracker.update(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    settle();

    // then
    assertThat(List.of(brokerTracker.enabled(), peerTracker.enabled(), thirdTracker.enabled()))
        .containsOnly(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldTakeTheGreaterViewOfItsPeersWhenItStartsAfterThem() throws IOException {
    // given two brokers that share a view
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    writeView(PEER, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    startBroker(BROKER, broker);
    startBroker(PEER, peer);
    settle();

    // when a third broker with an older view starts
    writeView(THIRD, ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startBroker(THIRD, cluster.addMember(THIRD));
    settle();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldTakeAGreaterViewThatItsGossiperKnewBeforeTheStart() {
    // given a gossiper that already holds the view of a peer, as gossip starts first in a broker
    peer.put(VIEW, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    cluster.sync();
    final var tracker = startTracker(BROKER);

    // when
    startGossip(broker, tracker);

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldTakeAGreaterViewWhenSubmittedBeforeTheTracker() throws IOException {
    // given
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0));
    peer.put(VIEW, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    cluster.sync();
    final var tracker = new LocalViewTracker(SUPPORTED, fileOf(BROKER));
    startGossip(broker, tracker);

    // when
    scheduler.submitActor(tracker);
    scheduler.workUntilDone();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @ParameterizedTest
  @MethodSource("unreadableViewFiles")
  void shouldLearnTheViewFromAPeerWhenItsViewFileCannotBeRead(final byte[] content)
      throws IOException {
    // given a peer that publishes its view from disk
    writeView(PEER, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    startBroker(PEER, peer);
    overwriteViewFile(BROKER, content);
    final var tracker = startTracker(BROKER);
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());

    // when
    startGossip(broker, tracker);
    settle();

    // then the broker takes the view, and writes it over the file it could not read
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(fileOf(BROKER).read()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldTakeAReceivedViewWithTheSameCapabilitiesAndANewerBehaviorVersion() throws IOException {
    // given
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    final var tracker = startBroker(BROKER, broker);

    // when
    peer.put(VIEW, ClusterBehavior.ofOrdinals(NEWER_VERSION, 0, 1));
    settle();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(NEWER_VERSION, 0, 1));
  }

  @ParameterizedTest
  @MethodSource("viewsThatAreNotGreater")
  void shouldIgnoreAReceivedViewThatIsNotGreater(final ClusterBehavior received)
      throws IOException {
    // given
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    final var tracker = startBroker(BROKER, broker);

    // when
    peer.put(VIEW, received);
    settle();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldKeepTheViewAndLogAnErrorWhenTheReceivedViewIsIncomparable() throws IOException {
    // given
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    final var tracker = startBroker(BROKER, broker);

    // when the peer has a capability that the broker lacks, and lacks one that the broker has
    peer.put(VIEW, ClusterBehavior.ofOrdinals(VERSION, 0, 2));
    settle();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(logs.messagesAt(Level.ERROR))
        .singleElement(STRING)
        .contains("Keeping the local view");
  }

  @ParameterizedTest
  @MethodSource("valuesThatDoNotDecode")
  void shouldIgnoreAReceivedValueThatDoesNotDecode(final byte[] value) throws IOException {
    // given
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startBroker(BROKER, broker);

    // when the peer writes the bytes under the name of the view
    peer.put(GossipKey.member(VIEW.name(), new RawBytesCodec()), value);
    settle();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    assertThat(broker.get(VIEW, PEER)).isEmpty();
  }

  @Test
  void shouldKeepTheViewWhenAPeerLeaves() {
    // given a broker that learned a view from a peer
    final var tracker = startBroker(BROKER, broker);
    peer.put(VIEW, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    settle();

    // when the peer leaves, so the gossiper reports an empty value for it
    final var gossipWarnings =
        captureGossipWarnings(
            () -> {
              cluster.removeMember(PEER);
              scheduler.workUntilDone();
            });

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(broker.get(VIEW, PEER)).isEmpty();
    assertThat(logs.messages()).isEmpty();
    assertThat(gossipWarnings).isEmpty();
  }

  @Test
  void shouldCatchUpAndPublishOnceWritingRecovers() throws IOException {
    // given a broker whose view directory is missing, so writing the view fails
    final var tracker = startBroker(BROKER, broker);
    final var brokerDirectory = directory.resolve(BROKER.id());
    Files.delete(brokerDirectory);
    // and a peer that publishes a view once
    peer.put(VIEW, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    settle();
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
    assertThat(viewOfBrokerSeenByPeer()).isEmpty();

    // when writing works again and the retry runs, without the peer publishing again
    Files.createDirectory(brokerDirectory);
    scheduler.updateClock(Duration.ofMinutes(2));
    settle();

    // then the broker writes the view and publishes it
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(fileOf(BROKER).read()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    assertThat(viewOfBrokerSeenByPeer()).contains(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
  }

  @Test
  void shouldStopReceivingWhenClosed() throws IOException {
    // given
    writeView(BROKER, ClusterBehavior.ofOrdinals(VERSION, 0));
    final var tracker = startTracker(BROKER);
    final var gossip = startGossip(broker, tracker);

    // when
    closeGossip(gossip);
    peer.put(VIEW, ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    settle();

    // then
    assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
  }

  @Test
  void shouldLeaveNothingBehindWhenClosed() {
    // given
    final var tracker = startTracker(BROKER);

    // when
    final var gossip = startAndCloseGossip(tracker);

    // then neither the tracker nor the gossiper holds on to it, so it can be garbage collected
    assertThat(isCollected(gossip)).isTrue();
  }

  @Test
  void shouldLeaveNothingBehindWhenItFailsToStart() {
    // given a gossiper that no longer works, so that publishing the view fails
    final var tracker = startTracker(BROKER);
    cluster.removeMember(BROKER);

    // when
    final var gossip = failToStartGossip(tracker);

    // then the tracker does not hold on to it, so it can be garbage collected
    assertThat(isCollected(gossip)).isTrue();
  }

  static Stream<Named<byte[]>> unreadableViewFiles() {
    return Stream.of(
        Named.of("an empty file", new byte[0]),
        Named.of("a damaged file", "not a view".getBytes(StandardCharsets.UTF_8)));
  }

  static Stream<Named<ClusterBehavior>> viewsThatAreNotGreater() {
    return Stream.of(
        Named.of("fewer capabilities", ClusterBehavior.ofOrdinals(VERSION, 0)),
        Named.of("an older behavior version", ClusterBehavior.ofOrdinals(OLDER_VERSION, 0, 1)),
        Named.of("the same view", ClusterBehavior.ofOrdinals(VERSION, 0, 1)));
  }

  static Stream<Named<byte[]>> valuesThatDoNotDecode() {
    final var greater = VIEW.codec().encode(ClusterBehavior.ofOrdinals(VERSION, 0, 1));
    return Stream.of(
        Named.of("no bytes", new byte[0]),
        Named.of("a greater view with a trailing byte", Arrays.copyOf(greater, greater.length + 1)),
        Named.of("bytes that are not a view", "not a view".getBytes(StandardCharsets.UTF_8)));
  }

  private LocalViewTracker startTracker(final MemberId member) {
    final var tracker = new LocalViewTracker(SUPPORTED, fileOf(member));
    scheduler.submitActor(tracker);
    scheduler.workUntilDone();
    trackers.add(tracker);
    return tracker;
  }

  private LocalViewTracker startBroker(final MemberId member, final ClusterGossiper gossiper) {
    final var tracker = startTracker(member);
    startGossip(gossiper, tracker);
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

  // runs in a separate frame, so that the test itself holds no reference to the gossip
  private WeakReference<LocalViewGossip> startAndCloseGossip(final LocalViewTracker tracker) {
    final var gossip = startGossip(broker, tracker);
    closeGossip(gossip);
    return new WeakReference<>(gossip);
  }

  // runs in a separate frame, so that the test itself holds no reference to the gossip
  private WeakReference<LocalViewGossip> failToStartGossip(final LocalViewTracker tracker) {
    final var gossip = new LocalViewGossip(broker, tracker);
    final var started = scheduler.submitActor(gossip);
    scheduler.workUntilDone();
    assertThat(started.isCompletedExceptionally()).isTrue();
    return new WeakReference<>(gossip);
  }

  // System.gc() is only a hint, so try a few times before concluding that something holds on to it
  private static boolean isCollected(final WeakReference<?> reference) {
    return IntStream.range(0, 20)
        .anyMatch(
            i -> {
              System.gc();
              return reference.get() == null;
            });
  }

  private LocalViewFile fileOf(final MemberId member) {
    try {
      return new LocalViewFile(Files.createDirectories(directory.resolve(member.id())));
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void writeView(final MemberId member, final ClusterBehavior view) throws IOException {
    fileOf(member).write(view);
  }

  private void overwriteViewFile(final MemberId member, final byte[] content) throws IOException {
    // write a view first, so that the file has the name that the tracker reads
    writeView(member, ClusterBehavior.ofOrdinals(VERSION, 0));
    try (final var files = Files.list(directory.resolve(member.id()))) {
      for (final var file : files.toList()) {
        Files.write(file, content);
      }
    }
  }

  private void updateAndWait(final LocalViewTracker tracker, final ClusterBehavior received) {
    tracker.update(received);
    scheduler.workUntilDone();
  }

  /** Gossips and runs the trackers until no view grows anymore. */
  private void settle() {
    List<ClusterBehavior> before;
    List<ClusterBehavior> after = views();
    do {
      before = after;
      cluster.sync();
      scheduler.workUntilDone();
      after = views();
    } while (!after.equals(before));
  }

  private List<ClusterBehavior> views() {
    return trackers.stream().map(LocalViewTracker::enabled).toList();
  }

  private Optional<ClusterBehavior> viewOfBrokerSeenByPeer() {
    cluster.sync();
    return peer.get(VIEW, BROKER);
  }

  // InMemoryGossipCluster catches exceptions from listeners and logs them at WARNING
  private static List<String> captureGossipWarnings(final Runnable action) {
    final var warnings = new ArrayList<String>();
    final var logger = java.util.logging.Logger.getLogger(InMemoryGossipCluster.class.getName());
    final var handler =
        new Handler() {
          @Override
          public void publish(final LogRecord record) {
            if (record.getLevel().intValue() >= java.util.logging.Level.WARNING.intValue()) {
              warnings.add(record.getMessage());
            }
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    logger.addHandler(handler);
    try {
      action.run();
    } finally {
      logger.removeHandler(handler);
    }
    return warnings;
  }

  /** Writes any bytes, so that a test can send a value that the view codec can't decode. */
  private static final class RawBytesCodec implements GossipCodec<byte[]> {

    @Override
    public byte[] encode(final byte[] value) {
      return value;
    }

    @Override
    public byte[] decode(final byte[] bytes) {
      return bytes;
    }
  }
}
