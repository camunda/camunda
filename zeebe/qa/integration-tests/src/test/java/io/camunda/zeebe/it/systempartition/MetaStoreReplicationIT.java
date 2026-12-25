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
import io.atomix.raft.storage.log.IndexedRaftLogEntry;
import io.atomix.raft.zeebe.ZeebeLogAppender.AppendListener;
import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.impl.entry.EntryCodec;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.NamespaceEntry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.Operation;
import io.camunda.zeebe.metadata.store.log.CommittedLog;
import io.camunda.zeebe.metadata.store.log.MetaStoreStateMachine;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.scheduler.ActorScheduler;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The meta store state machine on the real system partition: brokers 0 to 2 vote, broker 3 is a
 * passive member. Every replica applies the committed entries of the Raft log into the same state,
 * the passive one included, and rebuilds it from the log after a restart.
 */
@ZeebeIntegration
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class MetaStoreReplicationIT {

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

  private ActorScheduler scheduler;
  private final List<MetaStoreStateMachine> machines = new ArrayList<>();

  @BeforeEach
  void startScheduler() {
    scheduler =
        ActorScheduler.newActorScheduler()
            .setCpuBoundActorThreadCount(1)
            .setIoBoundActorThreadCount(1)
            .build();
    scheduler.start();
  }

  @AfterEach
  void stopScheduler() throws Exception {
    stopMachines();
    scheduler.stop().get(30, TimeUnit.SECONDS);
  }

  @Test
  void shouldApplyTheSameStateOnEveryReplicaIncludingThePassiveMember() {
    // given
    awaitRoles();
    startMachines();

    // when two writes are committed through the leader
    write(1, createConfigWith("a", 1));
    final var last = write(2, changeConfigWith("b", 2));

    // then every replica reaches the same state at the same position, the passive one too
    awaitApplied(last);
    assertThat(machines).allSatisfy(machine -> assertState(machine, last));
    assertThat(systemPartition(cluster.brokers().get(PASSIVE)).getRole()).isEqualTo(Role.PASSIVE);
  }

  @Test
  void shouldRebuildTheSameStateAfterARestartOfAllBrokers() {
    // given a state that every replica applied
    awaitRoles();
    startMachines();
    write(1, createConfigWith("a", 1));
    final var last = write(2, changeConfigWith("b", 2));
    awaitApplied(last);
    stopMachines();

    // when every broker restarts with its data
    cluster.shutdown();
    cluster.start().awaitCompleteTopology();
    awaitRoles();
    startMachines();

    // then the log is replayed into the same state on every replica, with the sequence continued;
    // the new leader's initial entry is applied as well, so the position is at or after the writes
    awaitApplied(last);
    assertThat(machines)
        .allSatisfy(
            machine -> {
              assertThat(machine.state().appliedPosition()).isGreaterThanOrEqualTo(last);
              assertContent(machine);
              assertThat(machine.lastSequence()).isEqualTo(2);
            });
  }

  private void assertState(final MetaStoreStateMachine machine, final long position) {
    assertThat(machine.state().appliedPosition()).isEqualTo(position);
    assertContent(machine);
  }

  private void assertContent(final MetaStoreStateMachine machine) {
    assertThat(machine.state().get(StoreKey.of(CONFIG, "a"))).isPresent();
    assertThat(machine.state().get(StoreKey.of(CONFIG, "b"))).isPresent();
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

  private void startMachines() {
    machines.clear();
    cluster
        .brokers()
        .values()
        .forEach(
            broker -> {
              final var machine =
                  new MetaStoreStateMachine(CommittedLog.of(systemPartition(broker).getServer()));
              scheduler.submitActor(machine).join();
              machines.add(machine);
            });
  }

  private void stopMachines() {
    machines.forEach(machine -> machine.closeAsync().join());
    machines.clear();
  }

  private void awaitApplied(final long index) {
    machines.forEach(machine -> machine.awaitApplied(index).join(60, TimeUnit.SECONDS));
  }

  /** Appends the entry as an application entry on the leader and returns its committed index. */
  private long write(final long sequence, final Entry entry) {
    final var appender =
        Awaitility.await("the leader can append")
            .atMost(Duration.ofSeconds(30))
            .until(
                () ->
                    cluster.brokers().values().stream()
                        .map(broker -> systemPartition(broker).getServer().getAppender())
                        .flatMap(Optional::stream)
                        .findFirst(),
                Optional::isPresent)
            .orElseThrow();
    final var committed = new CompletableFuture<Long>();
    final var index = new AtomicLong();
    appender.appendEntry(
        sequence,
        sequence,
        ByteBuffer.wrap(EntryCodec.encode(entry)),
        new AppendListener() {
          @Override
          public void onWriteError(final Throwable error) {
            committed.completeExceptionally(error);
          }

          @Override
          public void onWrite(final IndexedRaftLogEntry indexed) {
            index.set(indexed.index());
          }

          @Override
          public void onCommit(final long committedIndex, final long highestPosition) {
            committed.complete(committedIndex);
          }

          @Override
          public void onCommitError(final long failedIndex, final Throwable error) {
            committed.completeExceptionally(error);
          }
        });
    return committed.orTimeout(30, TimeUnit.SECONDS).join();
  }

  /** The first write creates the namespace with a key. */
  private static Entry createConfigWith(final String key, final int value) {
    return entry(new NamespaceEntry.Created(CONFIG, List.of(put(key, value))));
  }

  private static Entry changeConfigWith(final String key, final int value) {
    return entry(new NamespaceEntry.KeysChanged(CONFIG, List.of(put(key, value))));
  }

  private static Entry entry(final NamespaceEntry namespace) {
    return new Entry("8.11.0", 1_700_000_000_000L, List.of(namespace));
  }

  private static Operation put(final String key, final int value) {
    return new Operation.Put(key, StoreValue.of(new byte[] {(byte) value}));
  }

  private static RaftPartition systemPartition(final TestStandaloneBroker broker) {
    return broker.bean(Broker.class).getBrokerContext().getSystemPartition().raftPartition();
  }
}
