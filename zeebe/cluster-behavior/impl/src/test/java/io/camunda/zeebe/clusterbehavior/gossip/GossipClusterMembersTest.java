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
import static org.assertj.core.api.Assertions.entry;

import io.atomix.cluster.ClusterMembershipEvent;
import io.atomix.cluster.ClusterMembershipEvent.Type;
import io.atomix.cluster.ClusterMembershipEventListener;
import io.atomix.cluster.ClusterMembershipService;
import io.atomix.cluster.Member;
import io.atomix.cluster.MemberId;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.cluster.gossip.GossipCodec;
import io.camunda.zeebe.cluster.gossip.GossipKey;
import io.camunda.zeebe.cluster.gossip.testkit.InMemoryGossipCluster;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.members.ClusterMember;
import io.camunda.zeebe.clusterbehavior.members.ClusterMembers;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

final class GossipClusterMembersTest {

  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 0, null, null);
  private static final ClusterBehavior SET = ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2);
  private static final ClusterBehavior OTHER_SET = ClusterBehavior.ofOrdinals(VERSION, 0, 1);
  private static final MemberId LOCAL = MemberId.from("local");
  private static final MemberId PEER = MemberId.from("peer");

  private final LogCapturer logs = LogCapturer.capturing(GossipClusterMembers.class, Level.TRACE);
  private final InMemoryGossipCluster gossip = new InMemoryGossipCluster();
  private final ClusterGossiper localGossiper = gossip.addMember(LOCAL);
  private final ClusterGossiper peerGossiper = gossip.addMember(PEER);
  private final FakeMembershipService membership = new FakeMembershipService(LOCAL);
  private final GossipClusterMembers members = new GossipClusterMembers(membership, localGossiper);
  // the snapshots that the listener of subscribe() read, one per call
  private final List<Map<MemberId, ClusterMember>> seen = new ArrayList<>();

  @AfterEach
  void tearDown() {
    members.close();
    logs.close();
  }

  @Test
  void shouldGiveTheLocalMemberBeforeTheClusterStarts() {
    // given
    MemberGossip.publish(localGossiper, MemberType.BROKER, SET);

    // when
    final var snapshot = members.snapshot();

    // then
    assertThat(snapshot)
        .containsExactly(
            entry(LOCAL, new ClusterMember(LOCAL, MemberType.BROKER, Optional.of(SET))));
  }

  @Test
  void shouldGiveTheLocalMemberOnceWhenTheStartedClusterListsItToo() {
    // given
    membership.join(LOCAL);

    // when
    final var snapshot = members.snapshot();

    // then
    assertThat(snapshot).containsOnlyKeys(LOCAL);
  }

  @Test
  void shouldGiveThePublishedTypeAndSupportedSetOfEachMember() {
    // given
    MemberGossip.publish(localGossiper, MemberType.BROKER, SET);
    MemberGossip.publish(peerGossiper, MemberType.GATEWAY, OTHER_SET);
    gossip.sync();
    membership.join(PEER);

    // when
    final var snapshot = members.snapshot();

    // then
    assertThat(snapshot)
        .containsOnly(
            entry(LOCAL, new ClusterMember(LOCAL, MemberType.BROKER, Optional.of(SET))),
            entry(PEER, new ClusterMember(PEER, MemberType.GATEWAY, Optional.of(OTHER_SET))));
  }

  @Test
  void shouldGiveTheUnknownTypeToAMemberThatPublishedNothing() {
    // given a member of a version that doesn't publish its type
    membership.join(PEER);

    // when
    final var snapshot = members.snapshot();

    // then
    assertThat(snapshot)
        .containsEntry(PEER, new ClusterMember(PEER, MemberType.UNKNOWN, Optional.empty()));
  }

  @Test
  void shouldGiveTheTypeOfAMemberThatPublishedNoSupportedSet() {
    // given
    peerGossiper.put(MEMBER_TYPE, MemberType.BROKER);
    gossip.sync();
    membership.join(PEER);

    // when
    final var snapshot = members.snapshot();

    // then
    assertThat(snapshot)
        .containsEntry(PEER, new ClusterMember(PEER, MemberType.BROKER, Optional.empty()));
  }

  @Test
  void shouldGiveTheTypeOfAMemberWithAnUnreadableSupportedSet() {
    // given a set followed by a byte that doesn't belong to it
    peerGossiper.put(MEMBER_TYPE, MemberType.BROKER);
    final var set = SUPPORTED.codec().encode(SET);
    publishRawSupportedSet(Arrays.copyOf(set, set.length + 1));
    gossip.sync();
    membership.join(PEER);

    // when
    final var snapshot = members.snapshot();

    // then
    assertThat(snapshot)
        .containsEntry(PEER, new ClusterMember(PEER, MemberType.BROKER, Optional.empty()));
  }

  @ParameterizedTest(name = "{0}")
  @ValueSource(
      strings = {
        "", // no bytes
        "00", // zeroed bytes
        "03", // a type that a later version may add
        "0101", // a known type, followed by another byte
      })
  void shouldGiveTheUnknownTypeAndTheSupportedSetOfAMemberWithAnUnreadableType(final String hex) {
    // given
    publishRawType(HexFormat.of().parseHex(hex));
    peerGossiper.put(SUPPORTED, SET);
    gossip.sync();
    membership.join(PEER);

    // when
    final var snapshot = members.snapshot();

    // then
    assertThat(snapshot)
        .containsEntry(PEER, new ClusterMember(PEER, MemberType.UNKNOWN, Optional.of(SET)));
  }

  @Test
  void shouldLogNothingWhenReadingAnUnreadableType() {
    // given
    publishRawType(new byte[] {3});
    gossip.sync();
    membership.join(PEER);

    // when
    members.snapshot();
    members.snapshot();

    // then
    assertThat(logs.messages()).isEmpty();
  }

  @Test
  void shouldNotGiveAMemberThatLeft() {
    // given
    MemberGossip.publish(peerGossiper, MemberType.BROKER, SET);
    gossip.sync();
    membership.join(PEER);

    // when
    membership.leave(PEER);

    // then
    assertThat(members.snapshot()).doesNotContainKey(PEER);
  }

  @Test
  void shouldCallTheListenerWhenAMemberJoins() {
    // given
    subscribe();

    // when
    membership.join(PEER);

    // then
    assertThat(seen).isNotEmpty();
    assertThat(seen.getLast()).containsKey(PEER);
  }

  @Test
  void shouldCallTheListenerWhenAMemberLeaves() {
    // given
    membership.join(PEER);
    subscribe();

    // when
    membership.leave(PEER);

    // then
    assertThat(seen).isNotEmpty();
    assertThat(seen.getLast()).doesNotContainKey(PEER);
  }

  @Test
  void shouldCallTheListenerWhenAMemberPublishesAnotherType() {
    // given
    peerGossiper.put(MEMBER_TYPE, MemberType.BROKER);
    gossip.sync();
    membership.join(PEER);
    subscribe();

    // when
    peerGossiper.put(MEMBER_TYPE, MemberType.GATEWAY);
    gossip.sync();

    // then
    assertThat(seen).isNotEmpty();
    assertThat(seen.getLast().get(PEER).type()).isEqualTo(MemberType.GATEWAY);
  }

  @Test
  void shouldCallTheListenerWhenAMemberPublishesAnotherSupportedSet() {
    // given
    peerGossiper.put(SUPPORTED, SET);
    gossip.sync();
    membership.join(PEER);
    subscribe();

    // when
    peerGossiper.put(SUPPORTED, OTHER_SET);
    gossip.sync();

    // then
    assertThat(seen).isNotEmpty();
    assertThat(seen.getLast().get(PEER).supported()).contains(OTHER_SET);
  }

  @Test
  void shouldCallTheListenerWhenTheLocalMemberPublishes() {
    // given
    subscribe();

    // when
    MemberGossip.publish(localGossiper, MemberType.BROKER, SET);

    // then
    assertThat(seen).isNotEmpty();
    assertThat(seen.getLast())
        .containsEntry(LOCAL, new ClusterMember(LOCAL, MemberType.BROKER, Optional.of(SET)));
  }

  @ParameterizedTest
  @EnumSource(
      value = Type.class,
      names = {"REACHABILITY_CHANGED", "METADATA_CHANGED"})
  void shouldNotCallTheListenerWhenNoPublishedValueChanges(final Type type) {
    // given
    membership.join(PEER);
    subscribe();

    // when
    membership.post(type, PEER);

    // then
    assertThat(seen).isEmpty();
  }

  @Test
  void shouldStopCallingTheListenerWhenTheSubscriptionIsClosed() {
    // given
    final var handedOver = new ArrayList<Runnable>();
    final var subscription = members.subscribe(handedOver::add, () -> {});

    // when
    subscription.close();
    membership.join(PEER);

    // then the executor gets nothing either, so closed subscriptions don't pile up
    assertThat(handedOver).isEmpty();
  }

  @Test
  void shouldKeepCallingTheSameListenerThroughAnotherSubscription() {
    // given
    final var calls = new AtomicInteger();
    final Runnable listener = calls::incrementAndGet;
    final var first = members.subscribe(Runnable::run, listener);
    members.subscribe(Runnable::run, listener);

    // when
    first.close();
    membership.join(PEER);

    // then
    assertThat(calls).hasPositiveValue();
  }

  @Test
  void shouldNotRunACallThatTheExecutorHeldUntilTheSubscriptionWasClosed() {
    // given
    final var held = new ArrayList<Runnable>();
    final var calls = new AtomicInteger();
    final var subscription = members.subscribe(held::add, calls::incrementAndGet);
    membership.join(PEER);

    // when
    subscription.close();
    held.forEach(Runnable::run);

    // then
    assertThat(held).isNotEmpty();
    assertThat(calls).hasValue(0);
  }

  @Test
  void shouldCallTheOtherListenersWhenAnExecutorRejectsTheCall() {
    // given
    final Executor rejecting =
        command -> {
          throw new RejectedExecutionException("expected");
        };
    members.subscribe(rejecting, () -> {});
    subscribe();

    // when
    membership.join(PEER);

    // then
    assertThat(seen).isNotEmpty();
    assertThat(logs.messagesAt(Level.WARN))
        .contains("Failed to tell a listener that the cluster members changed");
  }

  @Test
  void shouldStopFollowingTheMembersWhenClosed() {
    // given
    members.close();
    subscribe();

    // when
    membership.join(PEER);
    MemberGossip.publish(peerGossiper, MemberType.BROKER, SET);
    MemberGossip.publish(localGossiper, MemberType.BROKER, SET);
    gossip.sync();

    // then
    assertThat(seen).isEmpty();
  }

  @Test
  void shouldIgnoreASecondClose() {
    // given
    members.close();

    // when
    members.close();
    subscribe();
    membership.join(PEER);

    // then
    assertThat(seen).isEmpty();
  }

  private ClusterMembers.Subscription subscribe() {
    return members.subscribe(Runnable::run, () -> seen.add(members.snapshot()));
  }

  private void publishRawType(final byte[] bytes) {
    peerGossiper.put(GossipKey.member(MEMBER_TYPE.name(), new RawBytesCodec()), bytes);
  }

  private void publishRawSupportedSet(final byte[] bytes) {
    peerGossiper.put(GossipKey.member(SUPPORTED.name(), new RawBytesCodec()), bytes);
  }

  /** A membership service whose members a test sets, and which posts events right away. */
  private static final class FakeMembershipService implements ClusterMembershipService {

    private final Member localMember;
    private final Map<MemberId, Member> members = new ConcurrentHashMap<>();
    private final List<ClusterMembershipEventListener> listeners = new CopyOnWriteArrayList<>();

    private FakeMembershipService(final MemberId localMember) {
      this.localMember = Member.builder(localMember).build();
    }

    private void join(final MemberId id) {
      final var member = Member.builder(id).build();
      members.put(id, member);
      post(Type.MEMBER_ADDED, member);
    }

    private void leave(final MemberId id) {
      post(Type.MEMBER_REMOVED, members.remove(id));
    }

    private void post(final Type type, final MemberId id) {
      post(type, members.get(id));
    }

    private void post(final Type type, final Member member) {
      listeners.forEach(listener -> listener.event(new ClusterMembershipEvent(type, member)));
    }

    @Override
    public Member getLocalMember() {
      return localMember;
    }

    @Override
    public Set<Member> getMembers() {
      return Set.copyOf(members.values());
    }

    @Override
    public Member getMember(final MemberId memberId) {
      return members.get(memberId);
    }

    @Override
    public void addListener(final ClusterMembershipEventListener listener) {
      listeners.add(listener);
    }

    @Override
    public void removeListener(final ClusterMembershipEventListener listener) {
      listeners.remove(listener);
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
