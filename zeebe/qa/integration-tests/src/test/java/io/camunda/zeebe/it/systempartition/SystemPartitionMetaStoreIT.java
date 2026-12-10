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
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.broker.systempartition.SystemPartition;
import io.camunda.zeebe.broker.systempartition.SystemPartitionMetaStore;
import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.Condition;
import io.camunda.zeebe.metadata.store.api.KeyEvent;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Subscription.CloseReason;
import io.camunda.zeebe.metadata.store.api.WatchListener;
import io.camunda.zeebe.metadata.store.api.Write;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.util.health.HealthStatus;
import java.time.Duration;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The store that the broker starts with the system partition: every broker has one, a write of one
 * broker reaches the others, and a stop of the broker closes the subscriptions before the store is
 * gone. Brokers 0 to 2 vote, broker 3 is a passive member.
 */
@ZeebeIntegration
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class SystemPartitionMetaStoreIT {

  private static final Namespace CONFIG = Namespace.cluster("config");
  private static final StoreKey KEY = StoreKey.of(CONFIG, "a");
  private static final StoreValue VALUE = StoreValue.of(new byte[] {1});
  private static final MemberId PASSIVE = MemberId.from("3");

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
  void shouldGiveEveryBrokerAStoreThatSeesTheWritesOfTheOthers() {
    // given a store on every broker, the passive member included
    cluster.awaitHealthyTopology();
    cluster.brokers().values().forEach(broker -> assertThat(metaStore(broker)).isNotNull());

    // when the passive member writes
    final var passive = cluster.brokers().get(PASSIVE);
    final var store = metaStore(passive).store();
    createNamespace(passive);
    store.batch(Batch.of(new Write.Put(KEY, VALUE, Condition.none()))).join(30, TimeUnit.SECONDS);

    // then every broker reads it from its own replica
    cluster
        .brokers()
        .values()
        .forEach(
            broker ->
                Awaitility.await("broker %s applied the write".formatted(broker.nodeId()))
                    .atMost(Duration.ofSeconds(60))
                    .untilAsserted(
                        () ->
                            assertThat(metaStore(broker).store().get(KEY).join(5, TimeUnit.SECONDS))
                                .hasValueSatisfying(
                                    value -> assertThat(value.current()).isEqualTo(VALUE))));
  }

  @Test
  void shouldCloseTheSubscriptionsAndFailTheCallsWhenTheBrokerStops() {
    // given a watch on a broker
    cluster.awaitHealthyTopology();
    final var broker = cluster.brokers().get(PASSIVE);
    final var store = metaStore(broker).store();
    createNamespace(broker);
    final var closed = new CopyOnWriteArrayList<CloseReason>();
    store.watch(
        KEY,
        new WatchListener<>() {
          @Override
          public void onEvent(final KeyEvent event) {}

          @Override
          public void onClosed(final CloseReason reason) {
            closed.add(reason);
          }
        },
        Runnable::run);

    // when the broker stops
    broker.stop();

    // then the watch was closed because of the store, and later calls fail
    assertThat(closed).containsExactly(CloseReason.STORE_CLOSED);
    assertThatThrownBy(() -> store.get(KEY).join(5, TimeUnit.SECONDS))
        .hasRootCauseInstanceOf(StoreClosedException.class);
  }

  @Test
  void shouldReportTheStoreInTheHealthOfTheSystemPartition() {
    // given
    cluster.awaitHealthyTopology();

    // then every broker reports its store as a component of its replica of the system partition
    cluster
        .brokers()
        .values()
        .forEach(
            broker ->
                Awaitility.await("broker %s reports its store".formatted(broker.nodeId()))
                    .atMost(Duration.ofSeconds(60))
                    .untilAsserted(
                        () -> {
                          assertThat(metaStore(broker).health().isReady()).isTrue();
                          assertThat(
                                  broker
                                      .bean(SpringBrokerBridge.class)
                                      .getBrokerHealthCheckService()
                                      .orElseThrow()
                                      .getHealthReport()
                                      .children()
                                      .get(
                                          ZeebePartition.componentName(
                                              SystemPartition.PARTITION_ID))
                                      .children())
                              .hasEntrySatisfying(
                                  "MetaStore",
                                  report ->
                                      assertThat(report.getStatus())
                                          .isEqualTo(HealthStatus.HEALTHY));
                        }));
  }

  /**
   * A write fails once the request timeout of the broker has passed, waiting for a leader included,
   * so the broker knows the leader of the system partition before it writes: a healthy topology
   * does not mean that the system partition has one yet.
   */
  private static void createNamespace(final TestStandaloneBroker broker) {
    Awaitility.await(
            "broker %s knows the leader of the system partition".formatted(broker.nodeId()))
        .atMost(Duration.ofSeconds(60))
        .until(
            () ->
                broker
                        .bean(BrokerClient.class)
                        .getTopologyManager()
                        .getTopology(PartitionId.SYSTEM_PARTITION_GROUP)
                        .getLeaderForPartition(SystemPartition.PARTITION_ID.number())
                    != null);
    final var namespaces = metaStore(broker).namespaces();
    namespaces.createNamespace(CONFIG).join(60, TimeUnit.SECONDS);
    // the replica of this broker applies the write shortly after it commits
    Awaitility.await("the replica of the broker has the namespace")
        .atMost(Duration.ofSeconds(60))
        .until(() -> namespaces.exists(CONFIG).join(5, TimeUnit.SECONDS));
  }

  private static SystemPartitionMetaStore metaStore(final TestStandaloneBroker broker) {
    return broker.bean(Broker.class).getBrokerContext().getMetaStore();
  }
}
