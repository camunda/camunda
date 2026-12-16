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
import io.atomix.raft.partition.RaftPartition;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStore;
import io.camunda.zeebe.metadata.store.api.KeyEvent;
import io.camunda.zeebe.metadata.store.api.KeyValue;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.NamespaceApi;
import io.camunda.zeebe.metadata.store.api.NamespaceChange;
import io.camunda.zeebe.metadata.store.api.NamespaceScope;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.Subscription;
import io.camunda.zeebe.metadata.store.api.WatchListener;
import io.camunda.zeebe.metadata.store.log.CommittedLog;
import io.camunda.zeebe.metadata.store.log.LeaderWriter;
import io.camunda.zeebe.metadata.store.log.MetaStoreStateMachine;
import io.camunda.zeebe.metadata.store.log.RaftClusterMetadataStore;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestReceiver;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestSender;
import io.camunda.zeebe.metadata.store.testkit.ClusterMetadataStoreContractTest;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.util.VersionUtil;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.agrona.CloseHelper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The contract of a cluster metadata store, run against the store on the real system partition of a
 * cluster of four brokers: brokers 0 to 2 vote, broker 3 is a passive member. A subclass picks the
 * broker whose store the contract runs against, so that it runs from a voter and from a passive
 * member, and its writes cross the cluster to whoever leads.
 *
 * <p>One cluster serves all tests of a class, and each test starts with every namespace deleted. A
 * write completes once it is committed and the broker's replica applies it shortly after, but the
 * contract reads what it wrote, so the store under test waits for its replica to apply a write.
 */
@Timeout(value = 10, unit = TimeUnit.MINUTES)
abstract class RaftMetaStoreContractIT extends ClusterMetadataStoreContractTest {

  private static TestCluster cluster;
  private static ActorScheduler scheduler;

  private final List<AutoCloseable> closers = new ArrayList<>();
  private final Map<MemberId, ReadingItsWrites> stores = new HashMap<>();
  private boolean closed;

  @BeforeAll
  static void startCluster() {
    scheduler =
        ActorScheduler.newActorScheduler()
            .setCpuBoundActorThreadCount(2)
            .setIoBoundActorThreadCount(1)
            .build();
    scheduler.start();
    cluster =
        TestCluster.builder()
            .withBrokersCount(4)
            .withPartitionsCount(4)
            .withReplicationFactor(3)
            .withEmbeddedGateway(true)
            .withBrokerConfig(
                broker ->
                    broker.withClusterConfig(
                        config -> config.getSystemPartition().setEnabled(true)))
            .build();
    cluster.start().awaitCompleteTopology();
    Awaitility.await("the system partition has one leader, three voters and a passive member")
        .atMost(Duration.ofSeconds(60))
        .untilAsserted(
            () ->
                assertThat(cluster.brokers().values())
                    .extracting(broker -> systemPartition(broker).getRole())
                    .containsExactlyInAnyOrder(
                        Role.LEADER, Role.FOLLOWER, Role.FOLLOWER, Role.PASSIVE));
  }

  @AfterAll
  static void stopCluster() throws Exception {
    // the scheduler is stopped, also when closing the cluster fails
    CloseHelper.closeAll(
        () -> {
          if (cluster != null) {
            cluster.close();
          }
        },
        () -> {
          if (scheduler != null) {
            scheduler.stop().get(30, TimeUnit.SECONDS);
          }
        });
  }

  /** The broker whose store the contract runs against. */
  protected abstract MemberId storeBroker();

  @Override
  protected StoreUnderTest startStore() {
    closed = false;
    try {
      return startStores();
    } catch (final RuntimeException | Error e) {
      // a setup that fails halfway leaves actors on the scheduler that all tests of the class share
      try {
        closeStore();
      } catch (final RuntimeException closeError) {
        e.addSuppressed(closeError);
      }
      throw e;
    }
  }

  private StoreUnderTest startStores() {
    for (final var entry : cluster.brokers().entrySet()) {
      final var replica = startReplica(entry.getValue());
      stores.put(
          entry.getKey(),
          new ReadingItsWrites(
              new RaftClusterMetadataStore(replica.machine, replica.sender), replica.machine));
    }
    final var store = stores.get(storeBroker());
    deleteEveryNamespace(store);
    return new StoreUnderTest(store, store);
  }

  @Override
  protected void closeStore() {
    if (closed) {
      return;
    }
    closed = true;
    // every closer runs, the last one registered first, even when another one fails
    final var failure = new IllegalStateException("Failed to close the stores");
    for (int i = closers.size() - 1; i >= 0; i--) {
      try {
        closers.get(i).close();
      } catch (final Exception e) {
        failure.addSuppressed(e);
      }
    }
    closers.clear();
    stores.clear();
    if (failure.getSuppressed().length > 0) {
      throw failure;
    }
  }

  @Test
  void shouldDeliverTheEventsOfAWriteThatAnotherBrokerMade() {
    // given a watch on this broker
    final var events = new CopyOnWriteArrayList<KeyEvent>();
    store.watch(key("a"), events::add, Runnable::run);

    // when every other broker writes its own key under it
    final var others = stores.entrySet().stream().filter(e -> !e.getKey().equals(storeBroker()));
    others.forEach(
        other ->
            join(
                other
                    .getValue()
                    .put(key("a." + other.getKey().id()), bytes("from " + other.getKey().id()))));

    // then the watch on this broker got each of them
    Awaitility.await("the watch got the writes of the other brokers")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () ->
                assertThat(events)
                    .extracting(event -> event.key().key())
                    .containsExactlyInAnyOrder(
                        stores.keySet().stream()
                            .filter(id -> !id.equals(storeBroker()))
                            .map(id -> "a." + id.id())
                            .toArray(String[]::new)));
  }

  private Replica startReplica(final TestStandaloneBroker broker) {
    final var server = systemPartition(broker).getServer();
    final var machine = new MetaStoreStateMachine(CommittedLog.of(server));
    scheduler.submitActor(machine).join();
    closers.add(() -> machine.closeAsync().join());
    // the machine replays the log after it started: reads see the earlier tests' writes once ready
    Awaitility.await("the replica of broker %s replayed its log".formatted(broker.nodeId()))
        .atMost(Duration.ofSeconds(30))
        .until(() -> machine.isReady(0));

    final var writer =
        new LeaderWriter(
            machine,
            server::getAppender,
            server::getTerm,
            VersionUtil.getVersion(),
            System::currentTimeMillis,
            Duration.ofSeconds(30));
    scheduler.submitActor(writer).join();
    closers.add(() -> writer.closeAsync().join());

    final var communication =
        broker.bean(Broker.class).getBrokerContext().getClusterServices().getCommunicationService();
    final var receiver =
        WriteRequestReceiver.register(
            communication, () -> systemPartition(broker).getRole() == Role.LEADER, writer);
    closers.add(receiver);
    final var sender =
        new WriteRequestSender(
            communication,
            RaftMetaStoreContractIT::leader,
            Duration.ofSeconds(30),
            Duration.ofMillis(50));
    scheduler.submitActor(sender).join();
    closers.add(() -> sender.closeAsync().join());
    return new Replica(machine, sender);
  }

  private static void deleteEveryNamespace(final NamespaceApi namespaces) {
    for (final var scope : NamespaceScope.values()) {
      for (final var namespace : namespaces.list(scope).join(30, TimeUnit.SECONDS)) {
        namespaces.deleteNamespace(namespace).join(30, TimeUnit.SECONDS);
      }
    }
  }

  private static MemberId leader() {
    return cluster.brokers().entrySet().stream()
        .filter(entry -> systemPartition(entry.getValue()).getRole() == Role.LEADER)
        .map(Map.Entry::getKey)
        .findFirst()
        .orElse(null);
  }

  /**
   * The highest commit index that a broker knows. A write is acknowledged once it is committed, so
   * the leader that committed it knows an index at or past it, also after it lost the leadership,
   * and an entry that is never committed is never awaited.
   */
  private static long highestCommitIndex() {
    long highest = 0;
    for (final var broker : cluster.brokers().values()) {
      try (final var reader = systemPartition(broker).getServer().openReader()) {
        highest = Math.max(highest, reader.seekToLast());
      }
    }
    return highest;
  }

  private static RaftPartition systemPartition(final TestStandaloneBroker broker) {
    return broker.bean(Broker.class).getBrokerContext().getSystemPartition().raftPartition();
  }

  private record Replica(MetaStoreStateMachine machine, WriteRequestSender sender) {}

  /** The store of the contract: a write completes once the replica of the broker applied it. */
  private static final class ReadingItsWrites implements ClusterMetadataStore, NamespaceApi {

    private final RaftClusterMetadataStore store;
    private final MetaStoreStateMachine machine;

    private ReadingItsWrites(
        final RaftClusterMetadataStore store, final MetaStoreStateMachine machine) {
      this.store = store;
      this.machine = machine;
    }

    @Override
    public ActorFuture<Optional<KeyValue>> get(final StoreKey key) {
      return store.get(key);
    }

    @Override
    public ActorFuture<List<KeyValue>> list(final StoreKey prefix) {
      return store.list(prefix);
    }

    @Override
    public Subscription watch(
        final StoreKey key, final WatchListener<KeyEvent> listener, final Executor executor) {
      return store.watch(key, listener, executor);
    }

    @Override
    public ActorFuture<Void> batch(final Batch batch) {
      return applied(() -> store.batch(batch));
    }

    @Override
    public ActorFuture<Void> createNamespace(final Namespace namespace) {
      return applied(() -> store.createNamespace(namespace));
    }

    @Override
    public ActorFuture<Boolean> exists(final Namespace namespace) {
      return store.exists(namespace);
    }

    @Override
    public ActorFuture<List<Namespace>> list(final NamespaceScope scope) {
      return store.list(scope);
    }

    @Override
    public ActorFuture<Void> deleteNamespace(final Namespace namespace) {
      return applied(() -> store.deleteNamespace(namespace));
    }

    @Override
    public Subscription watchNamespace(
        final NamespaceScope scope,
        final WatchListener<NamespaceChange> listener,
        final Executor executor) {
      return store.watchNamespace(scope, listener, executor);
    }

    private ActorFuture<Void> applied(final Supplier<ActorFuture<Void>> write) {
      final var result = new CompletableActorFuture<Void>();
      write
          .get()
          .onComplete(
              (ok, error) -> {
                if (error != null) {
                  result.completeExceptionally(error);
                  return;
                }
                machine
                    .awaitApplied(highestCommitIndex())
                    .onComplete(
                        (applied, appliedError) -> {
                          if (appliedError != null) {
                            result.completeExceptionally(appliedError);
                          } else {
                            complete(result);
                          }
                        },
                        Runnable::run);
              },
              Runnable::run);
      return result;
    }

    @SuppressWarnings("NullAway")
    private static void complete(final CompletableActorFuture<Void> result) {
      result.complete(null);
    }
  }
}
