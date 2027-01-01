/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior.gossip;

import static io.camunda.zeebe.clusterbehavior.gossip.ClusterBehaviorGossipKeys.MEMBER_TYPE;
import static io.camunda.zeebe.clusterbehavior.gossip.ClusterBehaviorGossipKeys.SUPPORTED;
import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.AtomixCluster;
import io.atomix.cluster.ClusterMembershipEvent;
import io.atomix.cluster.ClusterMembershipEvent.Type;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import io.atomix.cluster.Node;
import io.atomix.cluster.discovery.BootstrapDiscoveryProvider;
import io.atomix.cluster.protocol.SwimMembershipProtocol;
import io.camunda.zeebe.cluster.gossip.GossipCodec;
import io.camunda.zeebe.cluster.gossip.GossipKey;
import io.camunda.zeebe.cluster.gossip.MemberKey;
import io.camunda.zeebe.cluster.gossip.swim.SwimClusterGossiper;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.members.ClusterMember;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.camunda.zeebe.test.util.socket.SocketUtil;
import io.camunda.zeebe.util.SemanticVersion;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.agrona.CloseHelper;
import org.apache.logging.log4j.Level;
import org.awaitility.Awaitility;
import org.awaitility.core.ThrowingRunnable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Runs {@link GossipClusterMembers} on two SWIM members on localhost, to check what the in-memory
 * gossip of {@link GossipClusterMembersTest} can't: that values published before the start reach
 * the other members with the first news of the member, and what the other members see when it
 * restarts.
 */
final class GossipClusterMembersSwimTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 0, null, null);
  private static final ClusterBehavior SET = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2);
  private static final ClusterBehavior OTHER_SET = ClusterBehavior.ofOrdinals(VERSION, 0, 1);
  private static final int OBSERVER = 0;
  private static final int PEER = 1;
  private static final MemberId PEER_ID = MemberId.from("peer");
  private static final Duration GOSSIP_INTERVAL = Duration.ofMillis(50);

  /**
   * SWIM only looks for changes to a member's own properties when it gossips, so a member that
   * doesn't gossip during the test can only show the others the values it had when it started.
   */
  private static final Duration NO_GOSSIP_DURING_TEST = Duration.ofHours(1);

  private final List<Node> nodes = List.of(node("observer"), node(PEER_ID.id()));
  private final RunningMember[] running = new RunningMember[nodes.size()];

  @AfterEach
  void tearDown() {
    CloseHelper.closeAll(running);
  }

  @Test
  void shouldAnnounceTheTypeAndSupportedSetWithTheFirstNewsOfAMember() {
    // given
    final var observer = start(OBSERVER, publishing(MemberType.BROKER, SET));

    // when
    start(PEER, publishing(MemberType.GATEWAY, OTHER_SET), NO_GOSSIP_DURING_TEST);

    // then
    awaitAsserted(() -> assertThat(addedEvents(observer)).isNotEmpty());
    final var firstNews = addedEvents(observer).getFirst();
    assertThat(published(firstNews, MEMBER_TYPE)).contains(MemberType.GATEWAY);
    assertThat(published(firstNews, SUPPORTED)).contains(OTHER_SET);
    final var expected = new ClusterMember(PEER_ID, MemberType.GATEWAY, Optional.of(OTHER_SET));
    assertThat(observer.members().snapshot()).containsEntry(PEER_ID, expected);
    assertThat(observer.seenWithPeer()).isNotEmpty().containsOnly(expected);
  }

  @Test
  void shouldShowTheNewValuesOfAMemberThatRestartsRightAway() {
    // given
    final var observer = start(OBSERVER, publishing(MemberType.BROKER, SET));
    start(PEER, publishing(MemberType.BROKER, SET));
    final var before = new ClusterMember(PEER_ID, MemberType.BROKER, Optional.of(SET));
    awaitAsserted(() -> assertThat(observer.lastSeen()).containsEntry(PEER_ID, before));
    awaitAsserted(() -> assertThat(addedEvents(observer)).hasSize(1));

    // when
    stop(PEER);
    start(PEER, publishing(MemberType.BROKER, OTHER_SET), NO_GOSSIP_DURING_TEST);

    // then
    assertFirstNewsOfTheNewRunCarries(observer, OTHER_SET);
    final var after = new ClusterMember(PEER_ID, MemberType.BROKER, Optional.of(OTHER_SET));
    awaitAsserted(() -> assertThat(observer.lastSeen()).containsEntry(PEER_ID, after));
    assertThat(observer.members().snapshot()).containsEntry(PEER_ID, after);
  }

  @Test
  void shouldShowTheNewValuesOfAMemberThatRestartsAfterItWasRemoved() {
    // given
    final var observer = start(OBSERVER, publishing(MemberType.BROKER, SET));
    start(PEER, publishing(MemberType.BROKER, SET));
    final var before = new ClusterMember(PEER_ID, MemberType.BROKER, Optional.of(SET));
    awaitAsserted(() -> assertThat(observer.lastSeen()).containsEntry(PEER_ID, before));
    awaitAsserted(() -> assertThat(addedEvents(observer)).hasSize(1));
    stop(PEER);
    awaitAsserted(() -> assertThat(observer.lastSeen()).doesNotContainKey(PEER_ID));

    // when
    start(PEER, publishing(MemberType.BROKER, OTHER_SET), NO_GOSSIP_DURING_TEST);

    // then
    assertFirstNewsOfTheNewRunCarries(observer, OTHER_SET);
    final var after = new ClusterMember(PEER_ID, MemberType.BROKER, Optional.of(OTHER_SET));
    awaitAsserted(() -> assertThat(observer.lastSeen()).containsEntry(PEER_ID, after));
    assertThat(observer.members().snapshot()).containsEntry(PEER_ID, after);
  }

  @Test
  void shouldForgetTheValuesOfAMemberThatRestartsWithoutPublishing() {
    // given
    final var observer = start(OBSERVER, publishing(MemberType.BROKER, SET));
    start(PEER, publishing(MemberType.GATEWAY, SET));
    awaitAsserted(
        () ->
            assertThat(observer.lastSeen())
                .containsEntry(
                    PEER_ID, new ClusterMember(PEER_ID, MemberType.GATEWAY, Optional.of(SET))));

    // when a member of a version that doesn't publish its values takes the place of the member
    stop(PEER);
    start(PEER, gossiper -> {});

    // then
    final var unknown = new ClusterMember(PEER_ID, MemberType.UNKNOWN, Optional.empty());
    awaitAsserted(() -> assertThat(observer.lastSeen()).containsEntry(PEER_ID, unknown));
    assertThat(observer.members().snapshot()).containsEntry(PEER_ID, unknown);
  }

  @Test
  void shouldTellTheListenersWhenAMemberPublishesAfterItStarted() {
    // given
    final var observer = start(OBSERVER, publishing(MemberType.BROKER, SET));
    final var peer = start(PEER, gossiper -> {});
    awaitAsserted(
        () ->
            assertThat(observer.lastSeen())
                .containsEntry(
                    PEER_ID, new ClusterMember(PEER_ID, MemberType.UNKNOWN, Optional.empty())));

    // when
    MemberGossip.publish(peer.gossiper(), MemberType.GATEWAY, SET);

    // then
    final var published = new ClusterMember(PEER_ID, MemberType.GATEWAY, Optional.of(SET));
    awaitAsserted(() -> assertThat(observer.lastSeen()).containsEntry(PEER_ID, published));
  }

  @Test
  void shouldNotCallTheListenersWhenOnlyOtherPropertiesOfAMemberChange() {
    // given
    final var observer = start(OBSERVER, publishing(MemberType.BROKER, SET));
    final var peer = start(PEER, publishing(MemberType.BROKER, SET));
    awaitAsserted(() -> assertThat(addedEvents(observer)).isNotEmpty());
    final var callsBefore = observer.seen().size();

    // when the broker publishes its partition roles, as it does many times while it runs
    peer.atomix()
        .getMembershipService()
        .getLocalMember()
        .properties()
        .setProperty("brokerInfo", "partition roles");

    // then
    awaitAsserted(
        () ->
            assertThat(observer.events())
                .anySatisfy(
                    event -> {
                      assertThat(event.type()).isEqualTo(Type.METADATA_CHANGED);
                      assertThat(event.subject().id()).isEqualTo(PEER_ID);
                      assertThat(event.subject().properties()).containsKey("brokerInfo");
                    }));
    assertThat(observer.seen()).hasSize(callsBefore);
  }

  @Test
  void shouldWarnOnceAboutAnUnreadableTypeNotOnEveryRead() {
    try (final var warnings = LogCapturer.capturing(SwimClusterGossiper.class, Level.WARN)) {
      // given a member of a later version that publishes a type this version doesn't know
      final var observer = start(OBSERVER, publishing(MemberType.BROKER, SET));
      start(
          PEER,
          gossiper -> {
            gossiper.put(GossipKey.member(MEMBER_TYPE.name(), new RawBytesCodec()), new byte[] {3});
            gossiper.put(SUPPORTED, SET);
          });
      final var unreadable = new ClusterMember(PEER_ID, MemberType.UNKNOWN, Optional.of(SET));
      // waits for the listener instead of reading here: a read here could race with the observer's
      // first read of the type, and its warning could then come only during the reads below
      awaitAsserted(() -> assertThat(observer.lastSeen()).containsEntry(PEER_ID, unreadable));
      // one warning from each member: the peer read its own type when it started
      assertThat(typeWarnings(warnings)).hasSize(2);

      // when
      for (int read = 0; read < 100; read++) {
        assertThat(observer.members().snapshot()).containsEntry(PEER_ID, unreadable);
      }

      // then
      assertThat(typeWarnings(warnings)).hasSize(2);
    }
  }

  /**
   * Starts the member in the order a member must follow: it publishes its values before it starts
   * the cluster.
   */
  private RunningMember start(final int index, final Consumer<SwimClusterGossiper> publish) {
    return start(index, publish, GOSSIP_INTERVAL);
  }

  private RunningMember start(
      final int index, final Consumer<SwimClusterGossiper> publish, final Duration gossipInterval) {
    final var meterRegistry = new SimpleMeterRegistry();
    final var node = nodes.get(index);
    final var atomix =
        AtomixCluster.builder(meterRegistry)
            .withAddress(node.address())
            .withMemberId(node.id().id())
            .withMembershipProvider(new BootstrapDiscoveryProvider(nodes))
            .withMembershipProtocol(
                SwimMembershipProtocol.builder(meterRegistry)
                    .withGossipInterval(gossipInterval)
                    .withProbeInterval(Duration.ofMillis(100))
                    .withSyncInterval(Duration.ofSeconds(1))
                    .withFailureTimeout(Duration.ofSeconds(2))
                    .build())
            .build();
    final var membershipService = atomix.getMembershipService();
    final var gossiper = new SwimClusterGossiper(membershipService);
    gossiper.start();
    publish.accept(gossiper);
    final var members = new GossipClusterMembers(membershipService, gossiper);
    final var member = new RunningMember(atomix, gossiper, members);
    members.subscribe(Runnable::run, () -> member.seen().add(members.snapshot()));
    // added last, so the cluster members have handled each event before it is recorded here
    membershipService.addListener(member.events()::add);
    running[index] = member;
    atomix.start().join();
    return member;
  }

  private void stop(final int index) {
    final var member = running[index];
    running[index] = null;
    member.close();
  }

  private static Node node(final String id) {
    return Node.builder().withId(id).withPort(SocketUtil.getNextAddress().getPort()).build();
  }

  private static Consumer<SwimClusterGossiper> publishing(
      final MemberType type, final ClusterBehavior supported) {
    return gossiper -> MemberGossip.publish(gossiper, type, supported);
  }

  /**
   * Checks the event, not the snapshots the listener read: while SWIM replaces the old run with the
   * new one, a snapshot can briefly show the member without values, and that is expected.
   */
  private static void assertFirstNewsOfTheNewRunCarries(
      final RunningMember observer, final ClusterBehavior supported) {
    awaitAsserted(() -> assertThat(addedEvents(observer)).hasSize(2));
    final var firstNews = addedEvents(observer).getLast();
    assertThat(published(firstNews, MEMBER_TYPE)).contains(MemberType.BROKER);
    assertThat(published(firstNews, SUPPORTED)).contains(supported);
  }

  private static List<Member> addedEvents(final RunningMember observer) {
    return observer.events().stream()
        .filter(event -> event.type() == Type.MEMBER_ADDED)
        .map(ClusterMembershipEvent::subject)
        .filter(member -> member.id().equals(PEER_ID))
        .toList();
  }

  /** Reads a value the way the SWIM gossiper stores it in the properties of a member. */
  private static <T> Optional<T> published(final Member member, final MemberKey<T> key) {
    return Optional.ofNullable(member.properties().getProperty(key.name()))
        .map(Base64.getDecoder()::decode)
        .map(key.codec()::decode);
  }

  private static List<String> typeWarnings(final LogCapturer warnings) {
    return warnings.messagesAt(Level.WARN).stream()
        .filter(message -> message.contains("'" + MEMBER_TYPE.name() + "'"))
        .toList();
  }

  private static void awaitAsserted(final ThrowingRunnable assertion) {
    Awaitility.await()
        .atMost(Duration.ofSeconds(30))
        .pollInterval(Duration.ofMillis(20))
        .untilAsserted(assertion);
  }

  /**
   * A member with its cluster, its gossiper and its cluster members.
   *
   * @param seen the snapshots that a listener of the cluster members read, one per call
   * @param events the membership events, in the order the member got them
   */
  private record RunningMember(
      AtomixCluster atomix,
      SwimClusterGossiper gossiper,
      GossipClusterMembers members,
      List<Map<MemberId, ClusterMember>> seen,
      List<ClusterMembershipEvent> events)
      implements AutoCloseable {

    private RunningMember(
        final AtomixCluster atomix,
        final SwimClusterGossiper gossiper,
        final GossipClusterMembers members) {
      this(atomix, gossiper, members, new CopyOnWriteArrayList<>(), new CopyOnWriteArrayList<>());
    }

    private Map<MemberId, ClusterMember> lastSeen() {
      return seen.isEmpty() ? Map.of() : seen.getLast();
    }

    private List<ClusterMember> seenWithPeer() {
      return seen.stream()
          .filter(snapshot -> snapshot.containsKey(PEER_ID))
          .map(snapshot -> snapshot.get(PEER_ID))
          .toList();
    }

    /** Stops everything, even if stopping one part fails. */
    @Override
    public void close() {
      CloseHelper.closeAll(members, gossiper, () -> atomix.stop().join());
    }
  }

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
