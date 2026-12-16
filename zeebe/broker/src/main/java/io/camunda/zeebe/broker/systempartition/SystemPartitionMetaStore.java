/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.systempartition;

import io.atomix.cluster.MemberId;
import io.atomix.cluster.messaging.ClusterCommunicationService;
import io.atomix.raft.RaftServer.Role;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStore;
import io.camunda.zeebe.metadata.store.api.NamespaceApi;
import io.camunda.zeebe.metadata.store.log.CommittedLog;
import io.camunda.zeebe.metadata.store.log.LeaderWriter;
import io.camunda.zeebe.metadata.store.log.MetaStoreHealth;
import io.camunda.zeebe.metadata.store.log.MetaStoreStateMachine;
import io.camunda.zeebe.metadata.store.log.RaftClusterMetadataStore;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestReceiver;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestSender;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.util.VersionUtil;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The cluster metadata store of this broker, on its replica of the {@link SystemPartition}: the
 * state machine that applies the log, the writer that decides the writes while this broker leads,
 * and the receiver and sender that carry a write to the leader.
 *
 * <p>Starting it does not wait for the replica to be ready or to catch up: the state machine
 * applies the log as it becomes available, so what a consumer reads is complete only after that,
 * and a consumer refreshes its view later. Writes are retried by the sender until a leader answers
 * or its timeout passes.
 */
@NullMarked
public final class SystemPartitionMetaStore {
  private static final Duration RETRY_INTERVAL = Duration.ofMillis(100);

  private final MetaStoreStateMachine machine;
  private final LeaderWriter writer;
  private final WriteRequestSender sender;
  private final WriteRequestReceiver receiver;
  private final RaftClusterMetadataStore store;
  private final MetaStoreHealth health;

  private SystemPartitionMetaStore(
      final MetaStoreStateMachine machine,
      final LeaderWriter writer,
      final WriteRequestSender sender,
      final WriteRequestReceiver receiver,
      final LongSupplier leaderTerm) {
    this.machine = machine;
    this.writer = writer;
    this.sender = sender;
    this.receiver = receiver;
    store = new RaftClusterMetadataStore(machine, sender);
    health = new MetaStoreHealth(machine, leaderTerm, InstantSource.system());
  }

  /**
   * Starts the store on the replica of the system partition.
   *
   * @param leader the leader of the system partition, as the cluster knows it
   * @param requestTimeout how long a write waits for its answer, and for a leader to apply the
   *     initial entry of its term; the request timeout of the Raft partitions of the broker
   */
  public static ActorFuture<SystemPartitionMetaStore> start(
      final SystemPartition systemPartition,
      final ActorSchedulingService scheduler,
      final ClusterCommunicationService communication,
      final Supplier<@Nullable MemberId> leader,
      final Duration requestTimeout,
      final ConcurrencyControl concurrencyControl) {
    final ActorFuture<SystemPartitionMetaStore> started = concurrencyControl.createFuture();
    final var raftPartition = systemPartition.raftPartition();
    final var server = raftPartition.getServer();

    final var machine = new MetaStoreStateMachine(CommittedLog.of(server));
    final var writer =
        new LeaderWriter(
            machine,
            server::getAppender,
            server::getTerm,
            VersionUtil.getVersion(),
            System::currentTimeMillis,
            requestTimeout);
    final var sender =
        new WriteRequestSender(communication, leader, requestTimeout, RETRY_INTERVAL);

    // the machine first, as the writer reads its state; the sender last, as it needs neither
    concurrencyControl.runOnCompletion(
        submit(scheduler, machine),
        (machineStarted, machineError) -> {
          if (machineError != null) {
            started.completeExceptionally(machineError);
            return;
          }
          concurrencyControl.runOnCompletion(
              submit(scheduler, writer),
              (writerStarted, writerError) -> {
                if (writerError != null) {
                  failAfterClosing(concurrencyControl, started, writerError, List.of(machine));
                  return;
                }
                concurrencyControl.runOnCompletion(
                    submit(scheduler, sender),
                    (senderStarted, senderError) -> {
                      if (senderError != null) {
                        failAfterClosing(
                            concurrencyControl, started, senderError, List.of(writer, machine));
                        return;
                      }
                      final var receiver =
                          WriteRequestReceiver.register(
                              communication, () -> raftPartition.getRole() == Role.LEADER, writer);
                      started.complete(
                          new SystemPartitionMetaStore(
                              machine,
                              writer,
                              sender,
                              receiver,
                              () -> raftPartition.getRole() == Role.LEADER ? server.getTerm() : 0));
                    });
              });
        });
    return started;
  }

  /** Submits the actor, failing the future instead of throwing when the scheduler is stopping. */
  private static ActorFuture<Void> submit(
      final ActorSchedulingService scheduler, final Actor actor) {
    try {
      return scheduler.submitActor(actor);
    } catch (final RuntimeException e) {
      return CompletableActorFuture.completedExceptionally(e);
    }
  }

  /**
   * Fails the start once the actors are closed, one after the other: the system partition is
   * stopped next, and the machine may still be replaying its log.
   */
  private static void failAfterClosing(
      final ConcurrencyControl concurrencyControl,
      final ActorFuture<SystemPartitionMetaStore> started,
      final Throwable error,
      final List<Actor> actors) {
    if (actors.isEmpty()) {
      started.completeExceptionally(error);
      return;
    }
    concurrencyControl.runOnCompletion(
        actors.getFirst().closeAsync(),
        (closed, closeError) ->
            failAfterClosing(concurrencyControl, started, error, actors.subList(1, actors.size())));
  }

  /**
   * The health and the readiness of the store, a component of the health of the system partition. A
   * store whose log cannot be applied is started all the same, and reports it here.
   */
  public MetaStoreHealth health() {
    return health;
  }

  /** The store that consumers read, write and watch keys through. */
  public ClusterMetadataStore store() {
    return store;
  }

  /** The namespaces of the store, which consumers create, list and watch through. */
  public NamespaceApi namespaces() {
    return store;
  }

  /**
   * Stops the store: no write is received any more, pending and later calls fail with a {@link
   * io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException}, and
   * the state machine closes every subscription with {@code STORE_CLOSED} before it is gone.
   */
  public ActorFuture<@Nullable Void> stop(final ConcurrencyControl concurrencyControl) {
    final ActorFuture<@Nullable Void> stopped = concurrencyControl.createFuture();
    receiver.close();
    // the sender and the writer first, so that no write is left waiting on a machine that is gone
    concurrencyControl.runOnCompletion(
        sender.closeAsync(),
        (senderClosed, senderError) ->
            concurrencyControl.runOnCompletion(
                writer.closeAsync(),
                (writerClosed, writerError) ->
                    concurrencyControl.runOnCompletion(
                        machine.closeAsync(),
                        (machineClosed, machineError) -> {
                          final var error =
                              senderError != null
                                  ? senderError
                                  : writerError != null ? writerError : machineError;
                          if (error != null) {
                            stopped.completeExceptionally(error);
                          } else {
                            stopped.complete(null);
                          }
                        })));
    return stopped;
  }
}
