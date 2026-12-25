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

import io.atomix.raft.zeebe.ZeebeLogAppender;
import io.atomix.raft.zeebe.ZeebeLogAppender.AppendListener;
import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ConditionFailedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.NamespaceNotFoundException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.WriteFailedException;
import io.camunda.zeebe.metadata.store.api.Condition;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Write;
import io.camunda.zeebe.metadata.store.impl.entry.EntryCodec;
import io.camunda.zeebe.metadata.store.impl.state.Entry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.NamespaceEntry;
import io.camunda.zeebe.metadata.store.impl.state.Entry.Operation;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

final class LeaderWriterTest {

  private static final Namespace CONFIG = Namespace.cluster("config");
  private static final StoreValue ONE = StoreValue.of(new byte[] {1});
  private static final StoreValue TWO = StoreValue.of(new byte[] {2});
  private static final Duration READY_TIMEOUT = Duration.ofSeconds(1);

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  private final FakeCommittedLog log = new FakeCommittedLog();
  private final AtomicLong term = new AtomicLong(1);
  private final AtomicLong now = new AtomicLong(1_700_000_000_000L);
  private final AtomicBoolean leader = new AtomicBoolean(true);
  private final AtomicBoolean autoCommit = new AtomicBoolean(true);
  private final AtomicBoolean dropCommitReports = new AtomicBoolean();
  private final List<Long> sequences = new ArrayList<>();
  private final List<Runnable> uncommitted = new ArrayList<>();
  private final AtomicReference<Throwable> commitError = new AtomicReference<>();

  private MetaStoreStateMachine machine;
  private LeaderWriter writer;

  @BeforeEach
  void start() {
    // the term of a leader starts with an entry of its own, and the namespace exists
    log.appendRaftEntry(1);
    log.append(1, 1, EntryCodec.encode(entry(new NamespaceEntry.Created(CONFIG, List.of()))));
    log.commitAll();
    machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    writer =
        new LeaderWriter(
            machine,
            () -> leader.get() ? Optional.of(appender()) : Optional.empty(),
            term::get,
            "8.11.0",
            now::get,
            READY_TIMEOUT);
    scheduler.submitActor(writer);
    scheduler.workUntilDone();
  }

  @Test
  void shouldAnswerAWriteOnlyOnceItsEntryIsCommitted() {
    // given
    autoCommit.set(false);

    // when
    final var result = writer.write(put("a", ONE, Condition.none()));
    scheduler.workUntilDone();

    // then the entry is appended but the write is not answered
    assertThat(sequences).containsExactly(2L);
    assertThat(result).isNotDone();

    // when the entry commits
    uncommitted.forEach(Runnable::run);
    scheduler.workUntilDone();

    // then
    assertThat(result).isCompleted();
    assertThat(machine.state().get(key("a"))).isPresent();
  }

  @Test
  void shouldNotAppendAnEntryForAWriteThatChangesNothing() {
    // given
    write(put("a", ONE, Condition.none()));
    sequences.clear();

    // when the same value is written again
    final var result = writer.write(put("a", ONE, Condition.none()));
    scheduler.workUntilDone();

    // then
    assertThat(result).isCompleted();
    assertThat(sequences).isEmpty();
  }

  @Test
  void shouldFailAWriteWhoseConditionDoesNotHoldWithoutAnEntry() {
    // given
    write(put("a", ONE, Condition.none()));
    sequences.clear();

    // when
    final var result = writer.write(put("a", TWO, Condition.absent()));
    scheduler.workUntilDone();

    // then
    assertThat(result).isCompletedExceptionally();
    assertThatThrownBy(result::get).hasCauseInstanceOf(ConditionFailedException.class);
    assertThat(sequences).isEmpty();
  }

  @Test
  void shouldLetExactlyOneOfTwoConditionalWritesSucceed() {
    // given two writes that both need the key to be absent
    final var first = writer.write(put("a", ONE, Condition.absent()));
    final var second = writer.write(put("a", TWO, Condition.absent()));

    // when
    scheduler.workUntilDone();

    // then the second one is evaluated after the first was applied, and fails
    assertThat(first).isCompleted();
    assertThatThrownBy(second::get).hasCauseInstanceOf(ConditionFailedException.class);
    assertThat(machine.state().get(key("a")))
        .hasValueSatisfying(v -> assertThat(v.current()).isEqualTo(ONE));
    assertThat(sequences).containsExactly(2L);
  }

  @Test
  void shouldEvaluateTheNextWriteOnlyAfterTheEntryOfThePreviousOneIsApplied() {
    // given the entry of the first write commits, but this broker has not applied it yet
    log.deferNotifications();
    final var first = writer.write(put("a", ONE, Condition.none()));
    // the second write holds only if the first one is in the state that it is evaluated against
    final var second = writer.write(put("a", TWO, Condition.valueEquals(ONE)));
    scheduler.workUntilDone();

    // then the first is answered, as its entry is committed, and the second is not evaluated yet
    assertThat(first).isCompleted();
    assertThat(second).isNotDone();
    assertThat(sequences).containsExactly(2L);

    // when the broker applies the entry
    log.notifyListeners();
    scheduler.workUntilDone();

    // then the second one saw it
    assertThat(second).isCompleted();
    assertThat(sequences).containsExactly(2L, 3L);
  }

  @Test
  void shouldNotWaitForEverForAnEntryWhoseCommitIsNeverReported() {
    // given a leader that appended an entry, and then stopped being the leader before it reported
    // the commit, as Raft does when the commit comes after the role stopped
    dropCommitReports.set(true);
    final var lost = writer.write(put("a", ONE, Condition.none()));
    final var queued = writer.write(put("b", ONE, Condition.none()));
    scheduler.workUntilDone();
    leader.set(false);

    // when the writer checks on the write that is in flight
    scheduler.updateClock(Duration.ofMillis(100));
    scheduler.workUntilDone();

    // then it ends, and so does the one behind it, which was never appended
    assertThat(lost).isCompletedExceptionally();
    assertThat(queued).isCompletedExceptionally();
    assertThatThrownBy(lost::get).hasCauseInstanceOf(WriteFailedException.class);
    assertThatThrownBy(queued::get).hasCauseInstanceOf(WriteFailedException.class);
    assertThat(sequences).containsExactly(2L);

    // and the writer is not stuck: a leader again writes on, from the entry that was committed
    dropCommitReports.set(false);
    leader.set(true);
    final var next = writer.write(put("c", ONE, Condition.none()));
    scheduler.workUntilDone();
    assertThat(next).isCompleted();
    assertThat(sequences).containsExactly(2L, 3L);
  }

  @Test
  void shouldContinueTheSequenceOfTheLogAfterAChangeOfLeader() {
    // given a log with entries of an earlier leader, and a new term that has its initial entry
    log.append(
        2,
        1,
        EntryCodec.encode(
            entry(new NamespaceEntry.KeysChanged(CONFIG, List.of(new Operation.Put("b", ONE))))));
    term.set(2);
    log.appendRaftEntry(2);
    log.commitAll();
    scheduler.workUntilDone();

    // when
    final var result = writer.write(put("c", ONE, Condition.none()));
    scheduler.workUntilDone();

    // then the entry continues without a gap
    assertThat(result).isCompleted();
    assertThat(sequences).containsExactly(3L);
  }

  @Test
  void shouldNotEvaluateBeforeTheInitialEntryOfTheTermIsApplied() {
    // given a new leader whose initial entry is not committed yet
    term.set(2);
    final var initial = log.appendRaftEntry(2);

    // when
    final var result = writer.write(put("a", ONE, Condition.none()));
    scheduler.workUntilDone();

    // then it waits, and appends nothing
    assertThat(result).isNotDone();
    assertThat(sequences).isEmpty();

    // when the initial entry commits
    log.commit(initial);
    scheduler.updateClock(Duration.ofMillis(20));
    scheduler.workUntilDone();

    // then
    assertThat(result).isCompleted();
    assertThat(sequences).containsExactly(2L);
  }

  @Test
  void shouldFailAWriteWhenTheInitialEntryOfTheTermIsNotAppliedInTime() {
    // given
    term.set(2);
    log.appendRaftEntry(2);
    final var result = writer.write(put("a", ONE, Condition.none()));
    scheduler.workUntilDone();

    // when the time that it may wait has passed
    now.addAndGet(READY_TIMEOUT.toMillis() + 1);
    scheduler.updateClock(Duration.ofMillis(20));
    scheduler.workUntilDone();

    // then
    assertThatThrownBy(result::get).hasCauseInstanceOf(WriteFailedException.class);
    assertThat(sequences).isEmpty();
  }

  @Test
  void shouldRejectAWriteWithoutAnEntryWhenTheBrokerIsNotTheLeader() {
    // given a leader that just stepped down
    leader.set(false);

    // when
    final var result = writer.write(put("a", ONE, Condition.none()));
    scheduler.workUntilDone();

    // then
    assertThatThrownBy(result::get).hasCauseInstanceOf(WriteFailedException.class);
    assertThat(sequences).isEmpty();
  }

  @Test
  void shouldFailTheWaitingWritesWhenTheBrokerStopsBeingTheLeader() {
    // given a write in flight and another one queued behind it
    autoCommit.set(false);
    final var inFlight = writer.write(put("a", ONE, Condition.none()));
    final var queued = writer.write(put("b", ONE, Condition.none()));
    scheduler.workUntilDone();

    // when the broker steps down, and the entry in flight is committed
    leader.set(false);
    uncommitted.forEach(Runnable::run);
    scheduler.workUntilDone();

    // then the one in flight is answered, the queued one fails and appended nothing
    assertThat(inFlight).isCompleted();
    assertThatThrownBy(queued::get).hasCauseInstanceOf(WriteFailedException.class);
    assertThat(sequences).containsExactly(2L);
  }

  @Test
  void shouldFailAQueuedWriteOfAPreviousTermWhenTheBrokerLeadsAgain() {
    // given a write in flight and a check queued behind it, in term 1
    autoCommit.set(false);
    final var inFlight = writer.write(put("a", ONE, Condition.none()));
    final var queued = writer.write(Batch.of(new Write.Check(key("a"), Condition.exists())));
    scheduler.workUntilDone();

    // when the term ends and the broker leads again in term 2
    term.set(2);
    log.appendRaftEntry(2);
    log.commitAll();
    scheduler.updateClock(Duration.ofMillis(100));
    scheduler.workUntilDone();

    // then neither runs under the new leadership
    assertThatThrownBy(inFlight::get).hasCauseInstanceOf(WriteFailedException.class);
    assertThatThrownBy(queued::get).hasCauseInstanceOf(WriteFailedException.class);
  }

  @Test
  void shouldDrainALongQueueOfWritesThatChangeNothing() {
    // given a write in flight and a long queue of checks behind it, each finished without an entry
    write(put("a", ONE, Condition.none()));
    autoCommit.set(false);
    final var inFlight = writer.write(put("b", ONE, Condition.none()));
    final var checks = new ArrayList<CompletableFuture<Void>>();
    for (int i = 0; i < 20_000; i++) {
      checks.add(writer.write(Batch.of(new Write.Check(key("a"), Condition.exists()))));
    }
    scheduler.workUntilDone();

    // when the write in flight commits
    uncommitted.forEach(Runnable::run);
    scheduler.workUntilDone();

    // then every check is answered, with no stack overflow in between
    assertThat(inFlight).isCompleted();
    assertThat(checks).allSatisfy(check -> assertThat(check).isCompleted());
  }

  @Test
  void shouldFailAWriteWhoseEntryDoesNotCommit() {
    // given
    commitError.set(new IllegalStateException("stepped down"));

    // when
    final var result = writer.write(put("a", ONE, Condition.none()));
    scheduler.workUntilDone();

    // then
    assertThatThrownBy(result::get).hasCauseInstanceOf(WriteFailedException.class);
  }

  @Test
  void shouldDeleteANamespace() {
    // given
    write(put("a", ONE, Condition.none()));

    // when
    final var result = writer.deleteNamespace(CONFIG);
    scheduler.workUntilDone();

    // then
    assertThat(result).isCompleted();
    assertThat(machine.state().exists(CONFIG)).isFalse();
  }

  @Test
  void shouldFailToDeleteANamespaceThatDoesNotExist() {
    // when
    final var result = writer.deleteNamespace(Namespace.cluster("missing"));
    scheduler.workUntilDone();

    // then
    assertThatThrownBy(result::get).hasCauseInstanceOf(NamespaceNotFoundException.class);
    assertThat(sequences).isEmpty();
  }

  @Test
  void shouldFailAWriteAfterTheWriterClosed() {
    // given
    writer.closeAsync();
    scheduler.workUntilDone();

    // when
    final var result = writer.write(put("a", ONE, Condition.none()));
    scheduler.workUntilDone();

    // then
    assertThatThrownBy(result::get).hasCauseInstanceOf(StoreClosedException.class);
  }

  @Test
  void shouldNotKeepTheWritesThatTheClosingFailed() {
    // given a write that waits, and one that is submitted after the close
    autoCommit.set(false);
    final var waiting = writer.write(put("a", ONE, Condition.none()));
    scheduler.workUntilDone();

    // when
    writer.closeAsync();
    scheduler.workUntilDone();
    final var late = writer.write(put("b", ONE, Condition.none()));
    scheduler.workUntilDone();

    // then both failed, and the writer holds neither
    assertThatThrownBy(waiting::get).hasCauseInstanceOf(StoreClosedException.class);
    assertThatThrownBy(late::get).hasCauseInstanceOf(StoreClosedException.class);
    assertThat(writer.pendingWrites()).isZero();
  }

  private void write(final Batch batch) {
    final CompletableFuture<Void> result = writer.write(batch);
    scheduler.workUntilDone();
    assertThat(result).isCompleted();
  }

  /** A leader's appender over the fake log: it checks the sequence like Raft's entry validator. */
  private ZeebeLogAppender appender() {
    return (entry, listener) -> {
      final var writer = entry.dataWriter();
      final var data = new UnsafeBuffer(new byte[writer.getLength()]);
      writer.write(data, 0);
      final var expected = machine.lastSequence() + 1;
      if (entry.lowestPosition() != expected) {
        listener.onWriteError(
            new IllegalStateException(
                "Expected sequence %d, but got %d".formatted(expected, entry.lowestPosition())));
        return;
      }
      sequences.add(entry.lowestPosition());
      final var index = log.append(entry.lowestPosition(), term.get(), data.byteArray());
      final var error = commitError.get();
      if (dropCommitReports.get()) {
        log.commit(index);
      } else if (error != null) {
        listener.onCommitError(index, error);
      } else if (autoCommit.get()) {
        commit(index, entry.highestPosition(), listener);
      } else {
        uncommitted.add(() -> commit(index, entry.highestPosition(), listener));
      }
    };
  }

  private void commit(final long index, final long position, final AppendListener listener) {
    log.commit(index);
    listener.onCommit(index, position);
  }

  private static Batch put(final String key, final StoreValue value, final Condition condition) {
    return Batch.of(new Write.Put(key(key), value, condition));
  }

  private static StoreKey key(final String key) {
    return StoreKey.of(CONFIG, key);
  }

  private static Entry entry(final NamespaceEntry... namespaces) {
    return new Entry("8.11.0", 1_700_000_000_000L, List.of(namespaces));
  }
}
