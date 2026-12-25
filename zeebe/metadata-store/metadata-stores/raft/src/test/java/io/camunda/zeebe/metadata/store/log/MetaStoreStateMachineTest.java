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

import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ViewStalledException;
import io.camunda.zeebe.metadata.store.api.KeyEvent;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.NamespaceChange;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Subscription.CloseReason;
import io.camunda.zeebe.metadata.store.api.WatchListener;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.NamespaceEntry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.Operation;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

final class MetaStoreStateMachineTest {

  private static final Namespace CONFIG = Namespace.cluster("config");
  private static final StoreValue ONE = StoreValue.of(new byte[] {1});
  private static final StoreValue TWO = StoreValue.of(new byte[] {2});

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  private final FakeCommittedLog log = new FakeCommittedLog();

  @Test
  void shouldApplyACommittedEntry() {
    // given
    final var machine = start(log);
    final var index = log.append(create(CONFIG, put("a", ONE)));

    // when
    log.commit(index);
    final var applied = machine.awaitApplied(index);
    scheduler.workUntilDone();

    // then
    assertThat(applied).isDone();
    assertThat(machine.state().get(key("a")))
        .hasValueSatisfying(v -> assertThat(v.current()).isEqualTo(ONE));
    assertThat(machine.appliedIndex()).isEqualTo(index);
  }

  @Test
  void shouldNotApplyAnEntryBeforeItIsCommitted() {
    // given
    final var machine = start(log);
    final var committed = log.append(create(CONFIG));
    log.append(change(CONFIG, put("a", ONE)));
    log.commit(committed);
    scheduler.workUntilDone();

    // then
    assertThat(machine.appliedIndex()).isEqualTo(committed);
    assertThat(machine.state().list(key(""))).isEmpty();
  }

  @Test
  void shouldReplayTheWholeLogWhenItStarts() {
    // given a log that was written before this broker started
    log.append(create(CONFIG, put("a", ONE)));
    log.append(change(CONFIG, put("a", TWO), put("b", ONE)));
    log.commitAll();

    // when
    final var machine = start(log);

    // then
    assertThat(machine.appliedIndex()).isEqualTo(2);
    assertThat(machine.state().get(key("a")))
        .hasValueSatisfying(v -> assertThat(v.current()).isEqualTo(TWO));
    assertThat(machine.state().get(key("b"))).isPresent();
  }

  @Test
  void shouldStepOverEntriesThatAreNotApplicationEntries() {
    // given Raft's own entries around a write
    log.appendRaftEntry();
    log.append(create(CONFIG, put("a", ONE)));
    final var last = log.appendRaftEntry();
    log.commitAll();

    // when
    final var machine = start(log);

    // then they count as applied, so that a waiter for the last index is not left waiting
    assertThat(machine.appliedIndex()).isEqualTo(last);
    final var waiter = machine.awaitApplied(last);
    scheduler.workUntilDone();
    assertThat(waiter).isDone();
    assertThat(machine.state().get(key("a"))).isPresent();
  }

  @Test
  void shouldNotApplyAnEntryTwiceWhenTheCommitIndexIsAnnouncedAgain() {
    // given
    final var machine = start(log);
    final var index = log.append(create(CONFIG, put("a", ONE)));
    log.commit(index);
    scheduler.workUntilDone();

    // when the listener fires again for an index that was applied; a second apply would fail
    log.commit(index);
    log.commit(index);
    scheduler.workUntilDone();

    // then
    assertThat(machine.appliedIndex()).isEqualTo(index);
    assertThat(machine.state().get(key("a"))).isPresent();
  }

  @Test
  void shouldGiveTheSameStateAfterARestart() {
    // given
    final var first = start(log);
    log.append(create(CONFIG, put("a", ONE)));
    log.append(change(CONFIG, put("a", TWO)));
    log.commitAll();
    scheduler.workUntilDone();

    // when a new state machine reads the same log
    final var restarted = start(log);

    // then
    assertThat(restarted.state()).isEqualTo(first.state());
    assertThat(restarted.appliedIndex()).isEqualTo(first.appliedIndex());
  }

  @Test
  void shouldContinueTheSequenceAfterTheLastEntryOfALog() {
    // given a log that holds three application entries between two Raft entries
    log.appendRaftEntry();
    log.append(create(CONFIG));
    log.append(change(CONFIG, put("a", ONE)));
    log.append(change(CONFIG, put("a", TWO)));
    log.appendRaftEntry();
    log.commitAll();

    // when
    final var machine = start(log);

    // then the next entry that a leader writes has the sequence number after the last one
    assertThat(machine.lastSequence()).isEqualTo(3);
  }

  @Test
  void shouldCompleteAWaiterForAnIndexThatIsNotAppliedYetWhenItIs() {
    // given
    final var machine = start(log);
    final var index = log.append(create(CONFIG));
    final var applied = machine.awaitApplied(index);
    scheduler.workUntilDone();
    assertThat(applied).isNotDone();

    // when
    log.commit(index);
    scheduler.workUntilDone();

    // then
    assertThat(applied).isDone();
  }

  @Test
  void shouldCompleteAWaiterForAnIndexThatIsAlreadyApplied() {
    // given
    final var machine = start(log);
    final var index = log.append(create(CONFIG));
    log.commit(index);
    scheduler.workUntilDone();

    // when
    final var applied = machine.awaitApplied(index);
    scheduler.workUntilDone();

    // then
    assertThat(applied).isDone();
  }

  @Test
  void shouldDeliverTheChangesOfAnEntryToWatchers() {
    // given
    final var machine = start(log);
    log.append(create(CONFIG));
    log.commitAll();
    scheduler.workUntilDone();
    final var events = new ArrayList<KeyEvent>();
    machine.watches().watch(key("a"), (WatchListener<KeyEvent>) events::add, Runnable::run);
    scheduler.workUntilDone();

    // when
    final var index = log.append(change(CONFIG, put("a", ONE)));
    log.commit(index);
    scheduler.workUntilDone();

    // then
    assertThat(events).hasSize(1);
    assertThat(events.getFirst().type()).isEqualTo(KeyEvent.ChangeType.ADD);
  }

  @Test
  void shouldStallWhenAnEntryCannotBeReadAndNeverSkipIt() {
    // given an entry that no reader of this version can decode, then a good one
    final var machine = start(log);
    final var bad = log.append(new byte[] {(byte) 0xc1});
    final var after = log.append(create(CONFIG));
    final var events = new ArrayList<CloseReason>();
    machine
        .watches()
        .watchNamespace(
            CONFIG.scope(),
            new WatchListener<>() {
              @Override
              public void onEvent(final NamespaceChange event) {}

              @Override
              public void onClosed(final CloseReason reason) {
                events.add(reason);
              }
            },
            Runnable::run);
    scheduler.workUntilDone();

    // when
    log.commit(after);
    final var waiter = machine.awaitApplied(after);
    scheduler.workUntilDone();

    // then the machine stops at the bad entry: the later one is not applied, waiters fail and
    // watchers learn that the view stalled
    assertThat(machine.appliedIndex()).isLessThan(bad);
    assertThat(machine.state().exists(CONFIG)).isFalse();
    assertThat(waiter.isCompletedExceptionally()).isTrue();
    assertThat(waiter.getException()).isInstanceOf(ViewStalledException.class);
    assertThat(events).containsExactly(CloseReason.VIEW_STALLED);
  }

  @Test
  void shouldStallWhenAnEntryDoesNotFitTheState() {
    // given a change of a namespace that does not exist
    final var machine = start(log);
    final var bad = log.append(change(CONFIG, put("a", ONE)));

    // when
    log.commit(bad);
    final var waiter = machine.awaitApplied(bad);
    scheduler.workUntilDone();

    // then
    assertThat(machine.appliedIndex()).isZero();
    assertThat(waiter.getException()).isInstanceOf(ViewStalledException.class);
  }

  @Test
  void shouldFailWaitersAndStopListeningWhenItClosesAndEndWatches() {
    // given a waiter for an entry that is never committed
    final var machine = start(log);
    final var waiter = machine.awaitApplied(5);
    scheduler.workUntilDone();

    // when
    machine.closeAsync();
    scheduler.workUntilDone();

    // then
    assertThat(waiter.getException()).isInstanceOf(StoreClosedException.class);
    assertThat(log.hasListeners()).isFalse();
  }

  @Test
  void shouldFailAWaiterThatIsRegisteredAfterItClosed() {
    // given
    final var machine = start(log);
    machine.closeAsync();
    scheduler.workUntilDone();

    // when
    final var waiter = machine.awaitApplied(1);
    scheduler.workUntilDone();

    // then
    assertThat(waiter).isDone();
    assertThat(waiter.getException()).isInstanceOf(StoreClosedException.class);
  }

  @Test
  void shouldFailAWaiterWhoseRegistrationIsDiscardedByTheClosing() {
    // given
    final var machine = start(log);

    // when the registration is queued, then the actor closes before it runs
    final var waiter = machine.awaitApplied(5);
    machine.closeAsync();
    scheduler.workUntilDone();

    // then
    assertThat(waiter).isDone();
    assertThat(waiter.getException()).isInstanceOf(StoreClosedException.class);
  }

  @Test
  void shouldFailAReadThatIsDiscardedByTheClosing() {
    // given
    final var machine = start(log);

    // when the read is queued behind the close request, which discards it
    machine.closeAsync();
    final var read = machine.read(state -> state.appliedPosition());
    scheduler.workUntilDone();

    // then
    assertThat(read).isDone();
    assertThat(read.getException()).isInstanceOf(StoreClosedException.class);
  }

  @Test
  void shouldFailAReadThatIsQueuedBehindAnEntryThatStalls() {
    // given a machine with an entry that no reader can decode committed but not applied yet
    final var machine = start(log);
    log.commit(log.append(new byte[] {(byte) 0xc1}));

    // when the read is queued behind the entry
    final var read = machine.read(state -> state.appliedPosition());
    scheduler.workUntilDone();

    // then the read fails instead of answering from a state that no longer follows the log
    assertThat(machine.stalled()).isNotNull();
    assertThat(read).isDone();
    assertThat(read.getException()).isInstanceOf(ViewStalledException.class);
  }

  @Test
  void shouldAdvanceThePositionOfTheStateForEntriesThatAreNotApplicationEntries() {
    // given a write at index 1, then a Raft entry at index 2
    log.append(create(CONFIG, put("a", ONE)));
    final var last = log.appendRaftEntry();
    log.commitAll();

    // when
    final var machine = start(log);

    // then the view that a reader gets after awaiting the index is at that index
    assertThat(machine.state().appliedPosition()).isEqualTo(last);
    assertThat(machine.state().get(key("a"))).isPresent();
  }

  @Test
  void shouldAnswerAWaiterForAnEntryThatWasAppliedBeforeTheEntryThatStalls() {
    // given a waiter for the first entry
    final var machine = start(log);
    final var first = log.append(create(CONFIG, put("a", ONE)));
    final var bad = log.append(new byte[] {(byte) 0xc1});
    final var waiter = machine.awaitApplied(first);
    scheduler.workUntilDone();

    // when the good and the bad entry are committed together
    log.commit(bad);
    scheduler.workUntilDone();

    // then the published state holds the first entry, so its waiter is not failed for the second
    assertThat(machine.state().appliedPosition()).isEqualTo(first);
    assertThat(waiter.isCompletedExceptionally()).isFalse();
    assertThat(waiter).isDone();
  }

  @Test
  void shouldStartStalledWhenAnEntryOfTheLogCannotBeRead() {
    // given a committed log with an entry that no reader of this version can decode
    final var bad = log.append(new byte[] {(byte) 0xc1});
    log.commit(bad);

    // when
    final var machine = new MetaStoreStateMachine(log);
    final var started = scheduler.submitActor(machine);
    scheduler.workUntilDone();

    // then the machine starts, and its view has stalled before the entry
    assertThat(started.isCompletedExceptionally()).isFalse();
    assertThat(started).isDone();
    assertThat(machine.stalled()).isNotNull();
    assertThat(machine.appliedIndex()).isLessThan(bad);
  }

  @Test
  void shouldAnswerAnAwaitedIndexThatWasAppliedBeforeTheMachineStalled() {
    // given a machine that applied the first entry and stalled on the second
    final var machine = start(log);
    final var first = log.append(create(CONFIG, put("a", ONE)));
    final var bad = log.append(new byte[] {(byte) 0xc1});
    log.commit(bad);
    scheduler.workUntilDone();

    // when an index is awaited after the stall
    final var applied = machine.awaitApplied(first);
    final var notApplied = machine.awaitApplied(bad);
    scheduler.workUntilDone();

    // then the one that the state holds is answered, and the one it does not hold fails
    assertThat(applied).isDone();
    assertThat(applied.isCompletedExceptionally()).isFalse();
    assertThatThrownBy(notApplied::join).hasCauseInstanceOf(ViewStalledException.class);
  }

  @Test
  void shouldNotSkipAnEntryWhenTheLogDoesNotStartAtTheFirstIndex() {
    // given a log whose start was compacted away, so the first entry that it holds is index 5
    log.startAt(5);
    log.append(create(CONFIG, put("a", ONE)));
    log.commitAll();

    // when
    final var machine = new MetaStoreStateMachine(log);
    final var started = scheduler.submitActor(machine);
    scheduler.workUntilDone();

    // then the replica refuses to build a state from a suffix of the log
    assertThat(started.isCompletedExceptionally()).isFalse();
    assertThat(machine.stalled()).isNotNull();
    assertThat(machine.state().exists(CONFIG)).isFalse();
  }

  @Test
  void shouldBeReadyOnceItAppliedTheLogItHadWithoutCatchingUp() {
    // given a log whose last entry is not committed yet
    log.append(create(CONFIG, put("a", ONE)));
    log.commitAll();
    log.append(change(CONFIG, put("a", TWO)));
    final var machine = new MetaStoreStateMachine(log);
    assertThat(machine.isReady(0)).isFalse();

    // when
    scheduler.submitActor(machine);
    scheduler.workUntilDone();

    // then a follower is ready with the view that it has
    assertThat(machine.isReady(0)).isTrue();
  }

  @Test
  void shouldMakeALeaderReadyOnceItAppliedTheInitialEntryOfItsTerm() {
    // given a leader of term 2 whose initial entry is not committed yet
    log.append(create(CONFIG));
    log.commitAll();
    final var machine = start(log);
    final var initial = log.appendRaftEntry(2);
    assertThat(machine.isReady(2)).isFalse();

    // when
    log.commit(initial);
    scheduler.workUntilDone();

    // then
    assertThat(machine.isReady(2)).isTrue();
  }

  @Test
  void shouldNotBeReadyWhenTheViewStalledOrTheMachineClosed() {
    // given
    final var stalled = start(log);
    log.commit(log.append(new byte[] {(byte) 0xc1}));
    final var closed = start(new FakeCommittedLog());

    // when
    closed.closeAsync();
    scheduler.workUntilDone();

    // then
    assertThat(stalled.isReady(0)).isFalse();
    assertThat(closed.isReady(0)).isFalse();
  }

  private MetaStoreStateMachine start(final FakeCommittedLog log) {
    final var machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    scheduler.workUntilDone();
    return machine;
  }

  private static StoreKey key(final String key) {
    return StoreKey.of(CONFIG, key);
  }

  private static Entry create(final Namespace namespace, final Operation... operations) {
    return entry(new NamespaceEntry.Created(namespace, List.of(operations)));
  }

  private static Entry change(final Namespace namespace, final Operation... operations) {
    return entry(new NamespaceEntry.KeysChanged(namespace, List.of(operations)));
  }

  private static Entry entry(final NamespaceEntry... namespaces) {
    return new Entry("8.11.0", 1_700_000_000_000L, List.of(namespaces));
  }

  private static Operation put(final String key, final StoreValue value) {
    return new Operation.Put(key, value);
  }
}
