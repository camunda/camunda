/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.systempartition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.atomix.raft.partition.RaftPartition;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ConditionFailedException;
import io.camunda.zeebe.metadata.store.api.Condition;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Write;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestReceiver;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestReceiver.WriteHandler;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestSender;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.scheduler.ActorScheduler;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.agrona.CloseHelper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The write routing over the real cluster communication: a write that a broker sends, voter or
 * passive member, is handled by the leader of the system partition only, with the answer of its
 * handler returned, and it follows the leader when that changes.
 */
@ZeebeIntegration
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class MetaStoreWriteRoutingIT {

  private static final MemberId PASSIVE = MemberId.from("3");
  private static final Namespace CONFIG = Namespace.cluster("config");

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(4)
          .withPartitionsCount(4)
          .withReplicationFactor(3)
          .withEmbeddedGateway(true)
          .withBrokerConfig(
              broker ->
                  broker.withClusterConfig(config -> config.getSystemPartition().setEnabled(true)))
          .build();

  private final Map<MemberId, List<Batch>> handled = new ConcurrentHashMap<>();
  private final Map<MemberId, List<Namespace>> deleted = new ConcurrentHashMap<>();
  private final Map<MemberId, WriteRequestSender> senders = new ConcurrentHashMap<>();
  private final List<WriteRequestReceiver> receivers = new ArrayList<>();
  private volatile WriteHandlerBehavior behavior = WriteHandlerBehavior.SUCCEED;
  private ActorScheduler scheduler;

  @BeforeEach
  void startRouting() {
    scheduler =
        ActorScheduler.newActorScheduler()
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(1)
            .build();
    scheduler.start();
    awaitRoles();
    cluster
        .brokers()
        .forEach(
            (id, broker) -> {
              final var communication =
                  broker
                      .bean(Broker.class)
                      .getBrokerContext()
                      .getClusterServices()
                      .getCommunicationService();
              // replaces the receiver that the broker registered for the subject, so that the
              // test sees which broker handled a write instead of the broker's leader writer
              receivers.add(
                  WriteRequestReceiver.register(
                      communication,
                      () -> systemPartition(broker).getRole() == Role.LEADER,
                      new RecordingHandler(id)));
              final var sender =
                  new WriteRequestSender(
                      communication, this::leader, Duration.ofSeconds(30), Duration.ofMillis(100));
              scheduler.submitActor(sender).join();
              senders.put(id, sender);
            });
  }

  @AfterEach
  void stopRouting() throws Exception {
    // every resource is closed, also when closing another one fails
    CloseHelper.closeAll(
        () -> receivers.forEach(WriteRequestReceiver::close),
        () -> senders.values().forEach(sender -> sender.closeAsync().join()),
        () -> scheduler.stop().get(30, TimeUnit.SECONDS));
  }

  @Test
  void shouldHandleAWriteOfAPassiveMemberOnTheLeaderOnly() {
    // given
    final var leader = leader();
    final var batch = batch("a");

    // when the passive member, which cannot lead, sends the write
    senders.get(PASSIVE).send(batch).join(30, TimeUnit.SECONDS);

    // then only the leader handled it
    assertThat(leader).isNotEqualTo(PASSIVE);
    assertThat(handled).containsOnlyKeys(leader);
    assertThat(handled.get(leader)).containsExactly(batch);
  }

  @Test
  void shouldHandleADeletedNamespaceOfAFollowerOnTheLeaderOnly() {
    // given
    final var leader = leader();
    final var follower =
        cluster.brokers().keySet().stream()
            .filter(id -> !id.equals(leader) && !id.equals(PASSIVE))
            .findFirst()
            .orElseThrow();

    // when
    senders.get(follower).deleteNamespace(CONFIG).join(30, TimeUnit.SECONDS);

    // then
    assertThat(deleted).containsOnlyKeys(leader);
    assertThat(deleted.get(leader)).containsExactly(CONFIG);
  }

  @Test
  void shouldReturnTheErrorOfTheLeaderToTheSender() {
    // given a leader that rejects the write
    behavior = WriteHandlerBehavior.FAIL_CONDITION;

    // when
    final var result = senders.get(PASSIVE).send(batch("a"));

    // then the sender fails with the error of the handler, not with a timeout
    assertThatThrownBy(() -> result.join(30, TimeUnit.SECONDS))
        .hasRootCauseInstanceOf(ConditionFailedException.class);
  }

  @Test
  void shouldFollowTheLeaderWhenItChanges() {
    // given the leader that handled a first write
    final var oldLeader = leader();
    senders.get(PASSIVE).send(batch("a")).join(30, TimeUnit.SECONDS);

    // when the leader goes away and another voter takes over
    cluster.brokers().get(oldLeader).stop();
    Awaitility.await("another voter leads the system partition")
        .atMost(Duration.ofSeconds(60))
        .until(() -> leader() != null && !oldLeader.equals(leader()));
    final var newLeader = leader();
    final var next = batch("b");
    senders.get(PASSIVE).send(next).join(30, TimeUnit.SECONDS);

    // then the write was handled by the new leader
    assertThat(newLeader).isNotEqualTo(PASSIVE);
    assertThat(handled.get(newLeader)).containsExactly(next);
  }

  private MemberId leader() {
    return cluster.brokers().entrySet().stream()
        .filter(entry -> entry.getValue().isStarted())
        .filter(entry -> systemPartition(entry.getValue()).getRole() == Role.LEADER)
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(null);
  }

  private void awaitRoles() {
    Awaitility.await("the system partition has one leader, three voters and a passive member")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(cluster.brokers().values())
                    .extracting(broker -> systemPartition(broker).getRole())
                    .containsExactlyInAnyOrder(
                        Role.LEADER, Role.FOLLOWER, Role.FOLLOWER, Role.PASSIVE));
  }

  private static Batch batch(final String key) {
    return Batch.of(
        new Write.Put(StoreKey.of(CONFIG, key), StoreValue.of(new byte[] {1}), Condition.none()));
  }

  private static RaftPartition systemPartition(final TestStandaloneBroker broker) {
    return broker.bean(Broker.class).getBrokerContext().getSystemPartition().raftPartition();
  }

  private enum WriteHandlerBehavior {
    SUCCEED,
    FAIL_CONDITION
  }

  /** What the leader does with a write until the evaluation of writes exists: record it. */
  private final class RecordingHandler implements WriteHandler {
    private final MemberId member;

    private RecordingHandler(final MemberId member) {
      this.member = member;
    }

    @Override
    public CompletableFuture<Void> write(final Batch batch) {
      handled.computeIfAbsent(member, ignored -> new CopyOnWriteArrayList<>()).add(batch);
      if (behavior == WriteHandlerBehavior.FAIL_CONDITION) {
        return CompletableFuture.failedFuture(
            new ConditionFailedException("rejected by the test", List.of()));
      }
      return CompletableFuture.completedFuture(null);
    }

    @Override
    public CompletableFuture<Void> deleteNamespace(final Namespace namespace) {
      deleted.computeIfAbsent(member, ignored -> new CopyOnWriteArrayList<>()).add(namespace);
      return CompletableFuture.completedFuture(null);
    }
  }
}
