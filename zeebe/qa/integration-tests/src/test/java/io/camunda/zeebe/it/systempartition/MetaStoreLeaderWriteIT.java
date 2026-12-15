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
import io.camunda.zeebe.metadata.store.log.CommittedLog;
import io.camunda.zeebe.metadata.store.log.LeaderWriter;
import io.camunda.zeebe.metadata.store.log.MetaStoreStateMachine;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestReceiver;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestSender;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.util.VersionUtil;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.agrona.CloseHelper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The writes of every broker through the leader of the system partition: a state machine and a
 * leader writer run on each broker, and every broker sends its writes to whoever leads. Brokers 0
 * to 2 vote, broker 3 is a passive member.
 */
@ZeebeIntegration
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class MetaStoreLeaderWriteIT {

  private static final MemberId PASSIVE = MemberId.from("3");
  private static final Namespace CONFIG = Namespace.cluster("config");
  private static final StoreValue ONE = StoreValue.of(new byte[] {1});
  private static final StoreValue TWO = StoreValue.of(new byte[] {2});
  private static final TimeUnit SECONDS = TimeUnit.SECONDS;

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

  private final Map<MemberId, MetaStoreStateMachine> machines = new ConcurrentHashMap<>();
  private final Map<MemberId, LeaderWriter> writers = new ConcurrentHashMap<>();
  private final Map<MemberId, WriteRequestSender> senders = new ConcurrentHashMap<>();
  private final List<WriteRequestReceiver> receivers = new ArrayList<>();
  private ActorScheduler scheduler;

  @BeforeEach
  void startStores() {
    scheduler =
        ActorScheduler.newActorScheduler()
            .setCpuBoundActorThreadCount(2)
            .setIoBoundActorThreadCount(1)
            .build();
    scheduler.start();
    awaitRoles();
    cluster.brokers().forEach(this::startStore);
  }

  @AfterEach
  void stopStores() throws Exception {
    // every resource is closed, also when closing another one fails
    CloseHelper.closeAll(
        () -> receivers.forEach(WriteRequestReceiver::close),
        () -> senders.values().forEach(sender -> sender.closeAsync().join()),
        () -> writers.values().forEach(writer -> writer.closeAsync().join()),
        () -> machines.values().forEach(machine -> machine.closeAsync().join()),
        () -> scheduler.stop().get(30, TimeUnit.SECONDS));
  }

  @Test
  void shouldLetExactlyOneOfTwoConditionalWritesFromTwoBrokersSucceed() {
    // given the namespace
    final var follower = follower();
    senders.get(PASSIVE).send(Batch.of(new Write.CreateNamespace(CONFIG))).join(30, SECONDS);

    // when two brokers write the same absent key at the same time
    final var fromPassive = senders.get(PASSIVE).send(put("a", ONE, Condition.absent()));
    final var fromFollower = senders.get(follower).send(put("a", TWO, Condition.absent()));
    final var outcomes = List.of(outcome(fromPassive), outcome(fromFollower));

    // then exactly one of them succeeded, and the key holds its value
    assertThat(outcomes).containsExactlyInAnyOrder("written", "rejected");
    final var winner = outcomes.get(0).equals("written") ? ONE : TWO;
    awaitEveryReplica(
        machine ->
            assertThat(machine.state().get(StoreKey.of(CONFIG, "a")))
                .hasValueSatisfying(v -> assertThat(v.current()).isEqualTo(winner)));
  }

  @Test
  void shouldKeepAnAcknowledgedWriteAfterAChangeOfLeader() {
    // given a write that was acknowledged
    senders.get(PASSIVE).send(Batch.of(new Write.CreateNamespace(CONFIG))).join(30, SECONDS);
    senders.get(PASSIVE).send(put("a", ONE, Condition.absent())).join(30, SECONDS);
    final var oldLeader = leader();

    // when the leader goes away and another voter takes over
    machines.remove(oldLeader).closeAsync().join();
    writers.remove(oldLeader).closeAsync().join();
    cluster.brokers().get(oldLeader).stop();
    Awaitility.await("another voter leads the system partition")
        .atMost(Duration.ofSeconds(60))
        .until(() -> leader() != null && !oldLeader.equals(leader()));

    // then the write is still there, and the new leader writes on from it
    senders.get(PASSIVE).send(put("b", TWO, Condition.absent())).join(60, SECONDS);
    awaitEveryReplica(
        machine -> {
          assertThat(machine.state().get(StoreKey.of(CONFIG, "a"))).isPresent();
          assertThat(machine.state().get(StoreKey.of(CONFIG, "b"))).isPresent();
        });
  }

  @Test
  void shouldEvaluateAConditionalWriteAgainstTheStateOfTheOldLeaderOnTheNewLeader() {
    // given a write that the old leader acknowledged
    senders.get(PASSIVE).send(Batch.of(new Write.CreateNamespace(CONFIG))).join(30, SECONDS);
    senders.get(PASSIVE).send(put("a", ONE, Condition.absent())).join(30, SECONDS);

    // when the leader is stopped and another voter takes over
    stopLeader();

    // then the new leader, which rebuilt its state from the log, knows the key is taken
    final var taken = senders.get(PASSIVE).send(put("a", TWO, Condition.absent()));
    assertThatThrownBy(() -> taken.join(60, SECONDS))
        .hasRootCauseInstanceOf(ConditionFailedException.class);

    // and it applies a condition on the value that the old leader wrote
    senders.get(PASSIVE).send(put("a", TWO, Condition.valueEquals(ONE))).join(60, SECONDS);
    awaitEveryReplica(
        machine ->
            assertThat(machine.state().get(StoreKey.of(CONFIG, "a")))
                .hasValueSatisfying(v -> assertThat(v.current()).isEqualTo(TWO)));
  }

  @Test
  void shouldKeepEveryAcknowledgedWriteWhenTheLeaderIsStoppedWhileWritesAreInFlight() {
    // given a namespace, and many writes sent at once, each of a key of its own
    senders.get(PASSIVE).send(Batch.of(new Write.CreateNamespace(CONFIG))).join(30, SECONDS);
    final var sender = senders.get(PASSIVE);
    final var futures =
        new java.util.TreeMap<String, io.camunda.zeebe.scheduler.future.ActorFuture<Void>>();
    for (int i = 0; i < 300; i++) {
      final var key = "k%03d".formatted(i);
      futures.put(key, sender.send(put(key, ONE, Condition.absent())));
    }

    // when the leader is stopped after the first write is acknowledged
    futures.firstEntry().getValue().join(30, SECONDS);
    stopLeader();

    // then every write that was acknowledged is on every replica that is left
    final var acknowledged = new ArrayList<String>();
    futures.forEach(
        (key, future) -> {
          try {
            future.join(60, SECONDS);
            acknowledged.add(key);
          } catch (final Exception e) {
            // not acknowledged: the write may or may not have been applied
          }
        });
    assertThat(acknowledged).as("writes acknowledged after the leader was stopped").isNotEmpty();
    awaitEveryReplica(
        machine ->
            assertThat(acknowledged)
                .allSatisfy(
                    key -> assertThat(machine.state().get(StoreKey.of(CONFIG, key))).isPresent()));

    // and the replicas that are left hold the same keys
    Awaitility.await("the replicas that are left apply the same entries")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(
                        machines.values().stream()
                            .map(machine -> machine.state().list(StoreKey.of(CONFIG, "")))
                            .distinct())
                    .hasSize(1));
  }

  /**
   * Stops the broker of the leader without closing what runs on it first, and waits for another.
   */
  private void stopLeader() {
    final var oldLeader = leader();
    cluster.brokers().get(oldLeader).stop();
    final var machine = machines.remove(oldLeader);
    final var writer = writers.remove(oldLeader);
    senders.remove(oldLeader);
    Awaitility.await("another voter leads the system partition")
        .atMost(Duration.ofSeconds(60))
        .until(() -> leader() != null && !oldLeader.equals(leader()));
    // what ran on the stopped broker is closed after the fact, it cannot reach its log any more
    writer.closeAsync();
    machine.closeAsync();
  }

  private String outcome(final io.camunda.zeebe.scheduler.future.ActorFuture<Void> future) {
    try {
      future.join(30, SECONDS);
      return "written";
    } catch (final Exception e) {
      assertThatThrownBy(() -> future.join(1, SECONDS))
          .hasRootCauseInstanceOf(ConditionFailedException.class);
      return "rejected";
    }
  }

  private void awaitEveryReplica(final java.util.function.Consumer<MetaStoreStateMachine> check) {
    Awaitility.await("every replica applied the writes")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(() -> machines.values().forEach(check));
  }

  private void startStore(final MemberId id, final TestStandaloneBroker broker) {
    final var server = systemPartition(broker).getServer();
    final var machine = new MetaStoreStateMachine(CommittedLog.of(server));
    scheduler.submitActor(machine).join();
    machines.put(id, machine);

    final var writer =
        new LeaderWriter(
            machine,
            server::getAppender,
            server::getTerm,
            VersionUtil.getVersion(),
            System::currentTimeMillis,
            Duration.ofSeconds(30));
    scheduler.submitActor(writer).join();
    writers.put(id, writer);

    final var communication =
        broker.bean(Broker.class).getBrokerContext().getClusterServices().getCommunicationService();
    receivers.add(
        WriteRequestReceiver.register(
            communication, () -> systemPartition(broker).getRole() == Role.LEADER, writer));
    final var sender =
        new WriteRequestSender(
            communication, this::leader, Duration.ofSeconds(30), Duration.ofMillis(100));
    scheduler.submitActor(sender).join();
    senders.put(id, sender);
  }

  private MemberId leader() {
    return cluster.brokers().entrySet().stream()
        .filter(entry -> entry.getValue().isStarted())
        .filter(entry -> systemPartition(entry.getValue()).getRole() == Role.LEADER)
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(null);
  }

  private MemberId follower() {
    final var leader = leader();
    return cluster.brokers().keySet().stream()
        .filter(id -> !id.equals(leader) && !id.equals(PASSIVE))
        .findFirst()
        .orElseThrow();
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

  private static Batch put(final String key, final StoreValue value, final Condition condition) {
    return Batch.of(new Write.Put(StoreKey.of(CONFIG, key), value, condition));
  }

  private static RaftPartition systemPartition(final TestStandaloneBroker broker) {
    return broker.bean(Broker.class).getBrokerContext().getSystemPartition().raftPartition();
  }
}
