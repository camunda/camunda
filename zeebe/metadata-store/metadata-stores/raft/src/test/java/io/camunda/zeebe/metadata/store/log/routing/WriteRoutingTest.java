/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log.routing;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.atomix.cluster.messaging.MessagingException;
import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.ConditionFailedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.WriteFailedException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.WriteTimeoutException;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.StoreValue;
import io.camunda.zeebe.metadata.store.api.Write;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * The routing of a write, from a voter and from a passive member: three brokers on a fake cluster,
 * of which the first is the leader. Each one has a receiver, as every broker has one.
 */
final class WriteRoutingTest {

  private static final MemberId LEADER = MemberId.from("0");
  private static final MemberId VOTER = MemberId.from("1");
  private static final MemberId PASSIVE = MemberId.from("2");
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
  private static final Duration RETRY_DELAY = Duration.ofMillis(100);
  private static final Batch BATCH =
      Batch.of(
          new Write.Put(
              StoreKey.of(Namespace.cluster("config"), "a"), StoreValue.of(new byte[] {1})));

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  private final FakeCluster cluster = new FakeCluster();
  // the leader that the topology names, which is stale for a while after a change of leader
  private final AtomicReference<@Nullable MemberId> leader = new AtomicReference<>(LEADER);
  // the broker that is the leader of the system partition
  private final AtomicReference<MemberId> actualLeader = new AtomicReference<>(LEADER);
  private final List<Received> received = new CopyOnWriteArrayList<>();

  @Test
  void shouldReachTheLeaderFromAVoter() {
    // given
    startReceivers();

    // when
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();

    // then
    assertThat(written).isDone();
    assertThat(received).containsExactly(new Received(LEADER, BATCH));
  }

  @Test
  void shouldReachTheLeaderFromAPassiveMember() {
    // given
    startReceivers();

    // when
    final var written = sender(PASSIVE).send(BATCH);
    scheduler.workUntilDone();

    // then
    assertThat(written).isDone();
    assertThat(received).containsExactly(new Received(LEADER, BATCH));
  }

  @Test
  void shouldReachTheNewLeaderAfterTheLeaderChanged() {
    // given a request that reached the first leader
    startReceivers();
    final var sender = sender(PASSIVE);
    sender.send(BATCH);
    scheduler.workUntilDone();

    // when the voter becomes the leader
    actualLeader.set(VOTER);
    leader.set(VOTER);
    final var second = sender.send(BATCH);
    scheduler.workUntilDone();

    // then
    assertThat(second).isDone();
    assertThat(received).containsExactly(new Received(LEADER, BATCH), new Received(VOTER, BATCH));
  }

  @Test
  void shouldSendAgainWhenTheBrokerItReachedIsNotTheLeaderAnymore() {
    // given the topology still names the old leader, which the receivers know is not the leader
    startReceivers();
    actualLeader.set(VOTER);
    final var sender = sender(PASSIVE);

    // when
    final var written = sender.send(BATCH);
    scheduler.workUntilDone();
    assertThat(written).isNotDone();
    assertThat(received).isEmpty();

    // and the topology names the new leader
    leader.set(VOTER);
    scheduler.updateClock(RETRY_DELAY);
    scheduler.workUntilDone();

    // then
    assertThat(written).isDone();
    assertThat(received).containsExactly(new Received(VOTER, BATCH));
  }

  @Test
  void shouldWaitUntilTheLeaderIsKnown() {
    // given
    startReceivers();
    leader.set(null);
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();
    assertThat(written).isNotDone();

    // when
    leader.set(LEADER);
    scheduler.updateClock(RETRY_DELAY);
    scheduler.workUntilDone();

    // then
    assertThat(written).isDone();
  }

  @Test
  void shouldSendAgainWhenTheLeaderCannotBeReached() {
    // given a leader that is down
    startReceivers();
    cluster.stop(LEADER);
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();
    assertThat(written).isNotDone();

    // when the leader is up again
    startReceiver(LEADER);
    scheduler.updateClock(RETRY_DELAY);
    scheduler.workUntilDone();

    // then
    assertThat(written).isDone();
  }

  @Test
  void shouldFailWithATimeoutWhenNoLeaderAnswersInTime() {
    // given
    startReceivers();
    leader.set(null);
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();

    // when
    scheduler.updateClock(REQUEST_TIMEOUT);
    scheduler.workUntilDone();

    // then
    assertThat(written.isCompletedExceptionally()).isTrue();
    assertThat(written.getException()).isInstanceOf(WriteTimeoutException.class);
  }

  @Test
  void shouldAnswerTheWriteWhoseAnswerArrivesAtItsDeadline() {
    // given a leader that commits only once the deadline of the write is reached
    final var committed = new CompletableFuture<Void>();
    startReceiver(LEADER, committed);
    final var sender = sender(VOTER);
    final var written = sender.send(BATCH);
    scheduler.workUntilDone();
    assertThat(written).isNotDone();

    // when the answer and the deadline are both queued on the sender
    committed.complete(null);
    scheduler.updateClock(REQUEST_TIMEOUT);
    scheduler.workUntilDone();

    // then the write is answered, and the deadline that follows it does not fail the sender
    assertThat(written.isCompletedExceptionally()).isFalse();
    assertThat(written.isDone()).isTrue();
    final var next = sender.send(BATCH);
    scheduler.workUntilDone();
    assertThat(next.isDone()).isTrue();
    assertThat(next.isCompletedExceptionally()).isFalse();
  }

  @Test
  void shouldFailWithATimeoutWhenTheLeaderDoesNotAnswer() {
    // given a leader that never commits
    final var neverCommitted = new CompletableFuture<Void>();
    startReceiver(LEADER, neverCommitted);
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();
    assertThat(written).isNotDone();

    // when
    scheduler.updateClock(REQUEST_TIMEOUT);
    scheduler.workUntilDone();

    // then
    assertThat(written.getException()).isInstanceOf(WriteTimeoutException.class);
  }

  @Test
  void shouldReturnTheErrorOfTheLeaderAndNotSendAgain() {
    // given a leader that rejects the batch
    final var error = new ConditionFailedException("conditions failed", List.of());
    startReceiver(LEADER, CompletableFuture.failedFuture(error));

    // when
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();

    // then
    assertThat(written.getException())
        .isInstanceOf(ConditionFailedException.class)
        .hasMessage("conditions failed");
    assertThat(received).hasSize(1);
  }

  @Test
  void shouldAnswerAnErrorThatIsNotOfTheStoreAsAFailedWrite() {
    // given
    startReceiver(LEADER, CompletableFuture.failedFuture(new IllegalStateException("no quorum")));

    // when
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();

    // then
    assertThat(written.getException())
        .isInstanceOf(WriteFailedException.class)
        .hasMessageContaining("no quorum");
  }

  @Test
  void shouldNotCallTheHandlerOfABrokerThatIsNotTheLeader() {
    // given
    startReceivers();
    actualLeader.set(VOTER);

    // when the request reaches the former leader, which is not the leader any more
    sender(PASSIVE).send(BATCH);
    scheduler.workUntilDone();

    // then
    assertThat(received).isEmpty();
  }

  @Test
  void shouldNotSendAgainWhenTheAnswerIsLostAfterTheRequestMayHaveBeenDelivered() {
    // given a leader that commits the batch, but whose connection closes before the answer arrives
    startReceivers();
    cluster.loseAnswersOf(LEADER, new MessagingException.ConnectionClosed("closed"));

    // when
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();
    scheduler.updateClock(RETRY_DELAY);
    scheduler.workUntilDone();

    // then the batch was sent once, and the caller is told that it may have been committed
    assertThat(received).hasSize(1);
    assertThat(written.getException()).isInstanceOf(WriteTimeoutException.class);
  }

  @Test
  void shouldAnswerTheErrorOfAHandlerThatThrowsInsteadOfFailing() {
    // given a leader whose handler throws before it returns a future
    WriteRequestReceiver.register(
        cluster.communicationOf(LEADER),
        () -> true,
        batch -> {
          throw new ConditionFailedException("conditions failed", List.of());
        });

    // when
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();

    // then the rejection reaches the caller as it is
    assertThat(written.getException())
        .isInstanceOf(ConditionFailedException.class)
        .hasMessage("conditions failed");
  }

  @Test
  void shouldFailAWriteThatIsSentAfterTheSenderClosed() {
    // given
    startReceivers();
    final var sender = sender(VOTER);
    sender.closeAsync();
    scheduler.workUntilDone();

    // when
    final var written = sender.send(BATCH);
    scheduler.workUntilDone();

    // then
    assertThat(written.getException()).isInstanceOf(StoreClosedException.class);
    assertThat(received).isEmpty();
  }

  @Test
  void shouldFailAnOutstandingWriteWhenTheSenderCloses() {
    // given a leader that never commits
    startReceiver(LEADER, new CompletableFuture<>());
    final var sender = sender(VOTER);
    final var written = sender.send(BATCH);
    scheduler.workUntilDone();
    assertThat(written).isNotDone();

    // when
    sender.closeAsync();
    scheduler.workUntilDone();

    // then
    assertThat(written.getException()).isInstanceOf(StoreClosedException.class);
  }

  @Test
  void shouldRouteTheDeletionOfANamespaceToTheHandlerOfTheLeader() {
    // given a leader whose handler deletes namespaces
    final var deleted = new CopyOnWriteArrayList<Namespace>();
    WriteRequestReceiver.register(
        cluster.communicationOf(LEADER),
        () -> true,
        new WriteRequestReceiver.WriteHandler() {
          @Override
          public CompletableFuture<Void> write(final Batch batch) {
            return CompletableFuture.completedFuture(null);
          }

          @Override
          public CompletableFuture<Void> deleteNamespace(final Namespace namespace) {
            deleted.add(namespace);
            return CompletableFuture.completedFuture(null);
          }
        });

    // when a passive member deletes it
    final var written = sender(PASSIVE).deleteNamespace(Namespace.tenant("tenant-a"));
    scheduler.workUntilDone();

    // then
    assertThat(written).isDone();
    assertThat(deleted).containsExactly(Namespace.tenant("tenant-a"));
  }

  @Test
  void shouldNotSendAgainWhenTheAnswerCannotBeRead() {
    // given a leader whose answer is not a message
    final var requests = new CopyOnWriteArrayList<byte[]>();
    cluster
        .communicationOf(LEADER)
        .<byte[], byte[]>replyTo(
            WriteMessages.SUBJECT,
            bytes -> bytes,
            bytes -> {
              requests.add(bytes);
              return CompletableFuture.completedFuture(new byte[] {1, 2, 3});
            },
            bytes -> bytes);

    // when
    final var written = sender(VOTER).send(BATCH);
    scheduler.workUntilDone();
    scheduler.updateClock(RETRY_DELAY);
    scheduler.workUntilDone();

    // then the leader may have committed the batch: it is sent once, and the outcome is unknown
    assertThat(requests).hasSize(1);
    assertThat(written.getException()).isInstanceOf(WriteTimeoutException.class);
  }

  private void startReceivers() {
    startReceiver(LEADER);
    startReceiver(VOTER);
    startReceiver(PASSIVE);
  }

  private void startReceiver(final MemberId member) {
    startReceiver(member, CompletableFuture.completedFuture(null));
  }

  private void startReceiver(final MemberId member, final CompletableFuture<Void> outcome) {
    WriteRequestReceiver.register(
        cluster.communicationOf(member),
        () -> member.equals(actualLeader.get()),
        batch -> {
          received.add(new Received(member, batch));
          return outcome;
        });
  }

  private WriteRequestSender sender(final MemberId member) {
    final var sender =
        new WriteRequestSender(
            cluster.communicationOf(member), leader::get, REQUEST_TIMEOUT, RETRY_DELAY);
    scheduler.submitActor(sender);
    scheduler.workUntilDone();
    return sender;
  }

  private record Received(MemberId by, Batch batch) {}
}
