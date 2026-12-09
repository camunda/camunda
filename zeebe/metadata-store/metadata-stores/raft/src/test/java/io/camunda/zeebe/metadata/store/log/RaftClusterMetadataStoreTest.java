/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ViewStalledException;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.WatchListener;
import io.camunda.zeebe.metadata.store.log.routing.FakeCluster;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestSender;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

final class RaftClusterMetadataStoreTest {

  private static final Namespace CONFIG = Namespace.cluster("config");

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  private final FakeCommittedLog log = new FakeCommittedLog();

  @Test
  void shouldThrowFromAWatchWhenTheViewHasStalled() {
    // given a machine that stalled on an entry that no reader can decode
    final var machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    scheduler.workUntilDone();
    log.commit(log.append(new byte[] {(byte) 0xc1}));
    scheduler.workUntilDone();
    final var store = new RaftClusterMetadataStore(machine, sender());

    // when a watch is registered
    // then the API throws, instead of handing out a subscription that ended at once
    assertThatThrownBy(
            () -> store.watch(StoreKey.of(CONFIG, "a"), new NoOpListener<>(), Runnable::run))
        .isInstanceOf(ViewStalledException.class);
    assertThatThrownBy(
            () -> store.watchNamespace(CONFIG.scope(), new NoOpListener<>(), Runnable::run))
        .isInstanceOf(ViewStalledException.class);
  }

  private static WriteRequestSender sender() {
    final var member = MemberId.from("0");
    return new WriteRequestSender(
        new FakeCluster().communicationOf(member),
        () -> member,
        Duration.ofSeconds(5),
        Duration.ofMillis(100));
  }

  private static final class NoOpListener<T> implements WatchListener<T> {
    @Override
    public void onEvent(final T event) {}
  }
}
