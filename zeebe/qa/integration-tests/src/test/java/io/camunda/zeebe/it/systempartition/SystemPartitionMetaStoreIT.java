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

import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.broker.systempartition.SystemPartitionMetaStore;
import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Subscription.CloseReason;
import io.camunda.zeebe.metadata.store.api.Write;
import io.camunda.zeebe.metadata.store.log.RaftClusterMetadataStore;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.time.Duration;
import java.util.List;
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
    final var passive = metaStore(cluster.brokers().values().stream().skip(3).findFirst().get());
    final var store = passive.store();
    createNamespace(store);
    store
        .batch(
            Batch.of(
                new Write.Put(KEY, VALUE, io.camunda.zeebe.metadata.store.api.Condition.none())))
        .join(30, TimeUnit.SECONDS);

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
    final var broker = cluster.brokers().values().stream().skip(3).findFirst().orElseThrow();
    final var store = metaStore(broker).store();
    createNamespace(store);
    final var closed = new CopyOnWriteArrayList<CloseReason>();
    store.watch(
        KEY,
        new io.camunda.zeebe.metadata.store.api.WatchListener<>() {
          @Override
          public void onEvent(final io.camunda.zeebe.metadata.store.api.KeyEvent event) {}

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
    assertThat(List.copyOf(closed)).hasSize(1);
  }

  /** The sender of the store retries until the system partition has a leader that takes it. */
  private static void createNamespace(final RaftClusterMetadataStore store) {
    store.createNamespace(CONFIG).join(60, TimeUnit.SECONDS);
    // the replica of this broker applies the write shortly after it commits
    Awaitility.await("the replica of the broker has the namespace")
        .atMost(Duration.ofSeconds(60))
        .until(() -> store.exists(CONFIG).join(5, TimeUnit.SECONDS));
  }

  private static SystemPartitionMetaStore metaStore(final TestStandaloneBroker broker) {
    return broker.bean(Broker.class).getBrokerContext().getMetaStore();
  }
}
