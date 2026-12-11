/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.systempartition;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.systempartition.SystemPartitionMetaStore;
import io.camunda.zeebe.metadata.store.api.KeyEvent;
import io.camunda.zeebe.metadata.store.api.KeyValue;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Subscription.CloseReason;
import io.camunda.zeebe.metadata.store.api.WatchListener;
import io.camunda.zeebe.metadata.store.log.RaftClusterMetadataStore;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestHealthProbe;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The meta store on a cluster of real brokers, without zones. Brokers 0 to 2 vote in the system
 * partition and broker 3 is a passive member, so every scenario also covers a member that cannot
 * lead.
 *
 * <p>Limits of the first milestone that these tests rely on: a watch does not survive the stop of
 * its broker and is not replayed after a restart, so a restarted broker registers it again; the
 * start of the store does not block the start of the broker, so the tests wait for the store
 * themselves.
 */
@ZeebeIntegration
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class MetaStoreOnBrokersIT {

  private static final Namespace CONFIG = Namespace.cluster("config");
  private static final StoreKey PREFIX = StoreKey.of(CONFIG, "w");
  private static final int PASSIVE = 3;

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

  @Test
  void shouldDeliverTheSameEventsInTheSameOrderToTheWatchOfEveryBroker() {
    // given a watch on every broker
    cluster.awaitHealthyTopology();
    final var writer = store(PASSIVE);
    createNamespace(writer);
    final var watches = watchOnEveryBroker();

    // when the passive member and a voter write in turn
    for (int i = 0; i < 20; i++) {
      final var store = store(i % 2 == 0 ? PASSIVE : 0);
      store.put(StoreKey.of(CONFIG, "w.k" + i), value(i)).join(60, TimeUnit.SECONDS);
    }
    writer.delete(StoreKey.of(CONFIG, "w.k0")).join(60, TimeUnit.SECONDS);

    // then every watch saw the 21 events, in the order in which they committed
    final var first = watches.getFirst().events;
    Awaitility.await("the first watch got every event")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(() -> assertThat(first).hasSize(21));
    assertThat(first.getLast().type()).isEqualTo(KeyEvent.ChangeType.REMOVE);
    watches.forEach(
        watch ->
            Awaitility.await("broker %s got the same events".formatted(watch.broker))
                .atMost(Duration.ofSeconds(60))
                .untilAsserted(() -> assertThat(watch.events).isEqualTo(first)));
  }

  @Test
  void shouldKeepAcknowledgedWritesAndDeliverToWatchesWhenTheLeaderChanges() {
    // given a write that was acknowledged and watches on every broker
    cluster.awaitHealthyTopology();
    createNamespace(store(PASSIVE));
    final var watches = watchOnEveryBroker();
    store(PASSIVE).put(StoreKey.of(CONFIG, "w.before"), value(1)).join(60, TimeUnit.SECONDS);
    awaitEveryBroker(broker -> assertThat(read(broker, "w.before")).isPresent());

    // when the leader of the system partition stops
    final var leader = leaderOfTheSystemPartition();
    cluster.brokers().get(leader).stop();
    final var survivors =
        cluster.brokers().keySet().stream().filter(id -> !id.equals(leader)).toList();
    Awaitility.await("another voter leads the system partition")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(
                        survivors.stream()
                            .map(id -> systemPartitionRole(cluster.brokers().get(id)))
                            .filter(Role.LEADER::equals))
                    .hasSize(1));

    // and a survivor writes
    final var writer =
        survivors.contains(MemberId.from("3")) ? MemberId.from("3") : survivorVoter(leader);
    store(writer).put(StoreKey.of(CONFIG, "w.after"), value(2)).join(60, TimeUnit.SECONDS);

    // then the survivors have both writes, and their watches saw both in order
    for (final var id : survivors) {
      final var broker = cluster.brokers().get(id);
      Awaitility.await("broker %s has both writes".formatted(id))
          .atMost(Duration.ofSeconds(60))
          .untilAsserted(
              () -> {
                assertThat(read(broker, "w.before")).isPresent();
                assertThat(read(broker, "w.after")).isPresent();
              });
    }
    watches.stream()
        .filter(watch -> survivors.contains(watch.broker))
        .forEach(
            watch ->
                Awaitility.await("broker %s watched both writes".formatted(watch.broker))
                    .atMost(Duration.ofSeconds(60))
                    .untilAsserted(
                        () ->
                            assertThat(watch.events)
                                .extracting(event -> event.key().key())
                                .containsExactly("w.before", "w.after")));
  }

  @Test
  void shouldRebuildTheStateOfEveryBrokerAfterARestartOfAllBrokers() {
    // given acknowledged writes, one of them replaced and one deleted
    cluster.awaitHealthyTopology();
    final var writer = store(PASSIVE);
    createNamespace(writer);
    writer.put(StoreKey.of(CONFIG, "w.a"), value(1)).join(60, TimeUnit.SECONDS);
    writer.put(StoreKey.of(CONFIG, "w.b"), value(2)).join(60, TimeUnit.SECONDS);
    writer.put(StoreKey.of(CONFIG, "w.a"), value(3)).join(60, TimeUnit.SECONDS);
    writer.delete(StoreKey.of(CONFIG, "w.b")).join(60, TimeUnit.SECONDS);
    awaitEveryBroker(
        broker -> assertThat(read(broker, "w.a")).hasValueSatisfying(v -> hasValue(v, 3)));

    // when every broker restarts with its data
    cluster.shutdown();
    cluster.start().awaitCompleteTopology();
    cluster.awaitHealthyTopology();

    // then every broker replays the log into the same state, with the previous value kept
    awaitEveryBroker(
        broker -> {
          assertThat(read(broker, "w.a"))
              .hasValueSatisfying(
                  value -> {
                    hasValue(value, 3);
                    assertThat(value.previous()).isEqualTo(value(1));
                  });
          assertThat(read(broker, "w.b")).isEmpty();
        });

    // and the store still takes writes
    store(PASSIVE).put(StoreKey.of(CONFIG, "w.c"), value(4)).join(60, TimeUnit.SECONDS);
    awaitEveryBroker(
        broker -> assertThat(read(broker, "w.c")).hasValueSatisfying(v -> hasValue(v, 4)));
  }

  @Test
  void shouldProcessInstancesOnTheDataPartitionsWhileTheMetaStoreIsInUse() {
    // given a store that takes writes
    cluster.awaitHealthyTopology();
    createNamespace(store(PASSIVE));

    // when the data partitions process an instance and the store is written to meanwhile
    try (final var client = cluster.newClientBuilder().build()) {
      client
          .newDeployResourceCommand()
          .addProcessModel(
              Bpmn.createExecutableProcess("meta-store-process").startEvent().endEvent().done(),
              "meta-store-process.bpmn")
          .send()
          .join(60, TimeUnit.SECONDS);
      store(PASSIVE).put(StoreKey.of(CONFIG, "w.x"), value(1)).join(60, TimeUnit.SECONDS);
      final var result =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("meta-store-process")
              .latestVersion()
              .withResult()
              .send()
              .join(60, TimeUnit.SECONDS);

      // then the instance completed and the write is on every broker
      assertThat(result.getProcessInstanceKey()).isPositive();
      awaitEveryBroker(
          broker -> assertThat(read(broker, "w.x")).hasValueSatisfying(v -> hasValue(v, 1)));
    }
  }

  @Test
  void shouldProcessInstancesOnTheDataPartitionsWithoutTheSystemPartition() {
    // given a broker whose flag is off
    try (final var broker = new TestStandaloneBroker()) {
      broker.start().await(TestHealthProbe.READY);

      // when
      try (final var client = broker.newClientBuilder().build()) {
        client
            .newDeployResourceCommand()
            .addProcessModel(
                Bpmn.createExecutableProcess("no-meta-store").startEvent().endEvent().done(),
                "no-meta-store.bpmn")
            .send()
            .join(60, TimeUnit.SECONDS);
        final var result =
            client
                .newCreateInstanceCommand()
                .bpmnProcessId("no-meta-store")
                .latestVersion()
                .withResult()
                .send()
                .join(60, TimeUnit.SECONDS);

        // then the data partitions work as before and there is no store
        assertThat(result.getProcessInstanceKey()).isPositive();
        assertThat(broker.bean(Broker.class).getBrokerContext().getMetaStore()).isNull();
      }
    }
  }

  private List<Watch> watchOnEveryBroker() {
    // a watch needs the namespace in the view of its own broker, which applies it a little later
    awaitEveryBroker(
        broker -> assertThat(store(broker).exists(CONFIG).join(5, TimeUnit.SECONDS)).isTrue());
    return cluster.brokers().values().stream()
        .map(
            broker -> {
              final var watch = new Watch(broker.nodeId());
              store(broker).watch(PREFIX, watch, Runnable::run);
              return watch;
            })
        .toList();
  }

  private MemberId leaderOfTheSystemPartition() {
    final var leaders = new CopyOnWriteArrayList<MemberId>();
    Awaitility.await("the system partition has a leader")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () -> {
              leaders.clear();
              cluster
                  .brokers()
                  .forEach(
                      (id, broker) -> {
                        if (systemPartitionRole(broker) == Role.LEADER) {
                          leaders.add(id);
                        }
                      });
              assertThat(leaders).hasSize(1);
            });
    return leaders.getFirst();
  }

  private static Role systemPartitionRole(final TestStandaloneBroker broker) {
    return broker
        .bean(Broker.class)
        .getBrokerContext()
        .getSystemPartition()
        .raftPartition()
        .getRole();
  }

  private MemberId survivorVoter(final MemberId leader) {
    return Stream.of("0", "1", "2")
        .map(MemberId::from)
        .filter(id -> !id.equals(leader))
        .findFirst()
        .orElseThrow();
  }

  private RaftClusterMetadataStore store(final int nodeId) {
    return store(cluster.brokers().get(MemberId.from(String.valueOf(nodeId))));
  }

  private RaftClusterMetadataStore store(final MemberId id) {
    return store(cluster.brokers().get(id));
  }

  private static RaftClusterMetadataStore store(final TestStandaloneBroker broker) {
    return metaStore(broker).store();
  }

  private static SystemPartitionMetaStore metaStore(final TestStandaloneBroker broker) {
    return broker.bean(Broker.class).getBrokerContext().getMetaStore();
  }

  /**
   * The broker may not know the leader of the system partition yet when it is ready, and a write
   * then times out after the request timeout. A timeout does not say that the write was not
   * applied, so the namespace is created again only while it does not exist.
   */
  private static void createNamespace(final RaftClusterMetadataStore store) {
    Awaitility.await("the replica of the broker has the namespace")
        .atMost(Duration.ofSeconds(60))
        .until(
            () -> {
              if (!store.exists(CONFIG).join(5, TimeUnit.SECONDS)) {
                try {
                  store.createNamespace(CONFIG).join(10, TimeUnit.SECONDS);
                } catch (final Exception e) {
                  // a timeout, or a namespace that another attempt created: look again
                }
              }
              return store.exists(CONFIG).join(5, TimeUnit.SECONDS);
            });
  }

  private void awaitEveryBroker(final java.util.function.Consumer<TestStandaloneBroker> check) {
    cluster
        .brokers()
        .values()
        .forEach(
            broker ->
                Awaitility.await("broker %s".formatted(broker.nodeId()))
                    .atMost(Duration.ofSeconds(60))
                    .untilAsserted(() -> check.accept(broker)));
  }

  private static java.util.Optional<KeyValue> read(
      final TestStandaloneBroker broker, final String key) {
    return store(broker).get(StoreKey.of(CONFIG, key)).join(5, TimeUnit.SECONDS);
  }

  private static void hasValue(final KeyValue keyValue, final int expected) {
    assertThat(keyValue.current()).isEqualTo(value(expected));
  }

  private static StoreValue value(final int i) {
    return StoreValue.of(new byte[] {(byte) i});
  }

  private static final class Watch implements WatchListener<KeyEvent> {
    private final MemberId broker;
    private final List<KeyEvent> events = new CopyOnWriteArrayList<>();

    private Watch(final MemberId broker) {
      this.broker = broker;
    }

    @Override
    public void onEvent(final KeyEvent event) {
      events.add(event);
    }

    @Override
    public void onClosed(final CloseReason reason) {}
  }
}
