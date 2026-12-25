/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.atomix.cluster.messaging.ClusterCommunicationService;
import io.atomix.raft.partition.RaftPartition;
import io.atomix.raft.partition.impl.RaftPartitionServer;
import io.atomix.raft.storage.log.RaftLogReader;
import io.camunda.zeebe.metadata.store.log.MetaStoreStateMachine;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.SchedulingHints;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

final class SystemPartitionMetaStoreTest {
  private static final Duration TIME_OUT = Duration.ofSeconds(10);

  @RegisterExtension
  private final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension(2);

  private final SystemPartition systemPartition = mock(SystemPartition.class);
  private final RaftPartitionServer server = mock(RaftPartitionServer.class);
  private final RaftLogReader reader = mock(RaftLogReader.class);
  private final CountDownLatch replayed = new CountDownLatch(1);
  private final Caller caller = new Caller();

  @BeforeEach
  void setUp() {
    final var raftPartition = mock(RaftPartition.class);
    when(systemPartition.raftPartition()).thenReturn(raftPartition);
    when(raftPartition.getServer()).thenReturn(server);
    when(server.openReader()).thenReturn(reader);
  }

  @Test
  void shouldFailTheStartWhenTheSchedulerStopsWhileItStarts() {
    // given a scheduler that stops after the machine started
    final var scheduler =
        new SubmitFailingScheduler(
            actor -> {
              throw new IllegalStateException("Actor scheduler is not running");
            });

    // when
    final var started = start(scheduler);

    // then
    assertThat(started)
        .failsWithin(TIME_OUT)
        .withThrowableThat()
        .withRootCauseInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldFailTheStartOnlyOnceTheMachineFinishedReplayingAndClosed() throws Exception {
    // given a long replay, and a writer that fails to start
    when(reader.hasNext())
        .thenAnswer(ignored -> !replayed.await(TIME_OUT.toMillis(), TimeUnit.MILLISECONDS));
    final var writerFailed = new CountDownLatch(1);
    final var scheduler =
        new SubmitFailingScheduler(
            actor -> {
              writerFailed.countDown();
              return CompletableActorFuture.completedExceptionally(new RuntimeException("failed"));
            });

    // when the start fails while the machine replays
    final var started = start(scheduler);
    assertThat(writerFailed.await(TIME_OUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
    // a job of the caller runs after the one that saw the failure
    caller.call(() -> null).join();

    // then the start does not fail before the machine closed, as the replica is stopped next
    assertThat(started).isNotDone();
    replayed.countDown();
    assertThat(started).failsWithin(TIME_OUT);
    assertThat(((MetaStoreStateMachine) scheduler.submitted.getFirst()).isClosed()).isTrue();
  }

  /** Starts the store from an actor, like the broker's startup step. */
  private ActorFuture<SystemPartitionMetaStore> start(final ActorSchedulingService scheduler) {
    actorScheduler.get().submitActor(caller).join();
    return caller
        .call(
            () ->
                SystemPartitionMetaStore.start(
                    systemPartition,
                    scheduler,
                    mock(ClusterCommunicationService.class),
                    () -> null,
                    TIME_OUT,
                    caller.control()))
        .join();
  }

  /** Submits the machine, then answers every later submit with the given function. */
  private final class SubmitFailingScheduler implements ActorSchedulingService {
    private final List<Actor> submitted = new CopyOnWriteArrayList<>();
    private final Function<Actor, ActorFuture<Void>> laterSubmit;

    private SubmitFailingScheduler(final Function<Actor, ActorFuture<Void>> laterSubmit) {
      this.laterSubmit = laterSubmit;
    }

    @Override
    public ActorFuture<Void> submitActor(final Actor actor) {
      submitted.add(actor);
      return submitted.size() == 1
          ? actorScheduler.get().submitActor(actor)
          : laterSubmit.apply(actor);
    }

    @Override
    public ActorFuture<Void> submitActor(final Actor actor, final SchedulingHints hints) {
      return submitActor(actor);
    }
  }

  private static final class Caller extends Actor {
    private ConcurrencyControl control() {
      return actor;
    }
  }
}
