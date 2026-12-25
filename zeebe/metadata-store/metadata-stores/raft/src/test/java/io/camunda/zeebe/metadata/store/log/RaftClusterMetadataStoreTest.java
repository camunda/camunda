/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.NamespaceNotFoundException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ViewStalledException;
import io.camunda.zeebe.metadata.store.api.KeyEvent;
import io.camunda.zeebe.metadata.store.api.KeyValue;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Subscription.CloseReason;
import io.camunda.zeebe.metadata.store.api.WatchListener;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.NamespaceEntry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.Operation;
import io.camunda.zeebe.metadata.store.log.routing.FakeCluster;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestSender;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

final class RaftClusterMetadataStoreTest {

  private static final Namespace CONFIG = Namespace.cluster("config");
  private static final StoreValue ONE = StoreValue.of(new byte[] {1});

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

  @Test
  void shouldWatchANamespaceThatTheLogCreatesWhileItIsReplayed() {
    // given a log that created the namespace, which the started machine has not replayed yet
    log.append(create(CONFIG));
    log.commitAll();
    final var machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    final var store = new RaftClusterMetadataStore(machine, sender());
    final var listener = new RecordingListener();

    // when a watch is registered before the replay
    store.watch(StoreKey.of(CONFIG, "a"), listener, Runnable::run);
    scheduler.workUntilDone();
    log.commit(log.append(change(CONFIG, new Operation.Put("a", ONE))));
    scheduler.workUntilDone();

    // then it was registered after the replay found the namespace, and sees the next change
    assertThat(listener.events).extracting(KeyEvent::key).containsExactly(StoreKey.of(CONFIG, "a"));
    assertThat(listener.closed).isNull();
  }

  @Test
  void shouldEndAWatchMadeDuringTheReplayWhenTheNamespaceDoesNotExist() {
    // given a machine that has not replayed its log, which does not create the namespace
    log.append(create(Namespace.cluster("other")));
    log.commitAll();
    final var machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    final var store = new RaftClusterMetadataStore(machine, sender());
    final var listener = new RecordingListener();

    // when a watch is registered before the replay
    store.watch(StoreKey.of(CONFIG, "a"), listener, Runnable::run);
    scheduler.workUntilDone();

    // then the replay did not find the namespace, and the watch ends instead of throwing
    assertThat(listener.closed).isEqualTo(CloseReason.NAMESPACE_DELETED);
  }

  @Test
  void shouldThrowFromAWatchAfterTheReplayWhenTheNamespaceDoesNotExist() {
    // given a machine that replayed its log
    final var machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    scheduler.workUntilDone();
    final var store = new RaftClusterMetadataStore(machine, sender());

    // when a watch is registered on a namespace that does not exist
    // then the API throws, as the namespace is known to be missing
    assertThatThrownBy(
            () -> store.watch(StoreKey.of(CONFIG, "a"), new NoOpListener<>(), Runnable::run))
        .isInstanceOf(NamespaceNotFoundException.class);
  }

  @Test
  void shouldReadWhatTheLogHoldsWhileItIsReplayed() {
    // given a log that created the namespace, which the started machine has not replayed yet
    log.append(create(CONFIG));
    log.commitAll();
    final var machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    final var store = new RaftClusterMetadataStore(machine, sender());

    // when the namespace is read before the replay
    final var exists = store.exists(CONFIG);
    scheduler.workUntilDone();

    // then the read waited for the replay and sees the namespace
    assertThat(exists.join()).isTrue();
  }

  @Test
  void shouldNotLoseAChangeBetweenAWatchAndTheReadAfterIt() {
    // given a replayed machine and a change that is committed but not applied yet
    log.append(create(CONFIG));
    log.commitAll();
    final var machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    scheduler.workUntilDone();
    final var store = new RaftClusterMetadataStore(machine, sender());
    log.commit(log.append(change(CONFIG, new Operation.Put("a", ONE))));

    // when a watch is registered and the key is read right after it
    final var listener = new RecordingListener();
    store.watch(StoreKey.of(CONFIG, "a"), listener, Runnable::run);
    final var read = store.get(StoreKey.of(CONFIG, "a"));
    scheduler.workUntilDone();

    // then the change applied in between is seen by the read, as the watch was registered after it
    assertThat(listener.events).isEmpty();
    assertThat(read.join()).hasValueSatisfying(kv -> assertThat(kv.current()).isEqualTo(ONE));
  }

  @Test
  void shouldNotLoseAChangeBetweenAWatchAndTheReadAfterItWhenBothAreMadeOnTheActor() {
    // given a replayed machine
    log.append(create(CONFIG));
    log.commitAll();
    final var machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    scheduler.workUntilDone();
    final var store = new RaftClusterMetadataStore(machine, sender());
    final var listener = new RecordingListener();
    final List<ActorFuture<Optional<KeyValue>>> reads = new ArrayList<>();

    // when code on the machine's actor watches a key, a change of it is committed, and the key is
    // read; the commit is announced on the actor, so its apply is queued between the two
    store
        .exists(CONFIG)
        .onComplete(
            (ignored, error) -> {
              store.watch(StoreKey.of(CONFIG, "a"), listener, Runnable::run);
              log.commit(log.append(change(CONFIG, new Operation.Put("a", ONE))));
              reads.add(store.get(StoreKey.of(CONFIG, "a")));
            },
            Runnable::run);
    scheduler.workUntilDone();

    // then the read ran after the watch's registration, so it sees the change the watch missed
    assertThat(listener.events).isEmpty();
    assertThat(reads)
        .singleElement()
        .satisfies(
            read ->
                assertThat(read.join())
                    .hasValueSatisfying(kv -> assertThat(kv.current()).isEqualTo(ONE)));
  }

  private static Entry create(final Namespace namespace) {
    return entry(new NamespaceEntry.Created(namespace, List.of()));
  }

  private static Entry change(final Namespace namespace, final Operation... operations) {
    return entry(new NamespaceEntry.KeysChanged(namespace, List.of(operations)));
  }

  private static Entry entry(final NamespaceEntry namespace) {
    return new Entry("8.11.0", 1_700_000_000_000L, List.of(namespace));
  }

  private static WriteRequestSender sender() {
    final var member = MemberId.from("0");
    return new WriteRequestSender(
        new FakeCluster().communicationOf(member),
        () -> member,
        Duration.ofSeconds(5),
        Duration.ofMillis(100));
  }

  private static final class RecordingListener implements WatchListener<KeyEvent> {
    private final List<KeyEvent> events = new ArrayList<>();
    private @Nullable CloseReason closed;

    @Override
    public void onEvent(final KeyEvent event) {
      events.add(event);
    }

    @Override
    public void onClosed(final CloseReason reason) {
      closed = reason;
    }
  }

  private static final class NoOpListener<T> implements WatchListener<T> {
    @Override
    public void onEvent(final T event) {}
  }
}
