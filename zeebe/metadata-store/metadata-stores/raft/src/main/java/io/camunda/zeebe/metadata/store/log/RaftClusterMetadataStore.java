/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStore;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException;
import io.camunda.zeebe.metadata.store.api.KeyEvent;
import io.camunda.zeebe.metadata.store.api.KeyValue;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.api.NamespaceApi;
import io.camunda.zeebe.metadata.store.api.NamespaceChange;
import io.camunda.zeebe.metadata.store.api.NamespaceScope;
import io.camunda.zeebe.metadata.store.api.StoreKey;
import io.camunda.zeebe.metadata.store.api.Subscription;
import io.camunda.zeebe.metadata.store.api.WatchListener;
import io.camunda.zeebe.metadata.store.api.Write;
import io.camunda.zeebe.metadata.store.impl.state.StoreState;
import io.camunda.zeebe.metadata.store.log.routing.WriteRequestSender;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Executor;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;

/**
 * The cluster metadata store on the system partition, in place of the in-memory one. Reads and
 * watches are served from this broker's replica, the state that its {@link MetaStoreStateMachine}
 * applied from the log, whatever the role of the broker. Writes are sent to the leader of the
 * system partition, also when this broker is the leader, so that every write takes the same path
 * and the same single writer decides it.
 *
 * <p>A write completes once it is committed, and this broker's replica applies it shortly after, so
 * a read that follows may not see it yet. A role change does not end a watch: the state machine
 * keeps applying the log in every role.
 *
 * <p>The store owns neither the state machine nor the sender; whoever starts them closes them, and
 * calls fail with a {@link
 * io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.StoreClosedException} once they
 * are closed.
 */
public final class RaftClusterMetadataStore implements ClusterMetadataStore, NamespaceApi {

  private final MetaStoreStateMachine machine;
  private final WriteRequestSender sender;

  public RaftClusterMetadataStore(
      final MetaStoreStateMachine machine, final WriteRequestSender sender) {
    this.machine = machine;
    this.sender = sender;
  }

  @Override
  public ActorFuture<Optional<KeyValue>> get(final StoreKey key) {
    return read(state -> state.get(key));
  }

  @Override
  public ActorFuture<List<KeyValue>> list(final StoreKey prefix) {
    return read(state -> state.list(prefix));
  }

  @Override
  public Subscription watch(
      final StoreKey key, final WatchListener<KeyEvent> listener, final Executor executor) {
    requireWatchable();
    return machine.watches().watch(key, listener, executor);
  }

  @Override
  public ActorFuture<Void> batch(final Batch batch) {
    return sender.send(batch);
  }

  @Override
  public ActorFuture<Void> createNamespace(final Namespace namespace) {
    return batch(Batch.of(new Write.CreateNamespace(namespace)));
  }

  @Override
  public ActorFuture<Boolean> exists(final Namespace namespace) {
    return read(state -> state.exists(namespace));
  }

  @Override
  public ActorFuture<List<Namespace>> list(final NamespaceScope scope) {
    return read(state -> state.namespaces(scope));
  }

  @Override
  public ActorFuture<Void> deleteNamespace(final Namespace namespace) {
    return sender.deleteNamespace(namespace);
  }

  @Override
  public Subscription watchNamespace(
      final NamespaceScope scope,
      final WatchListener<NamespaceChange> listener,
      final Executor executor) {
    requireWatchable();
    return machine.watches().watchNamespace(scope, listener, executor);
  }

  /**
   * Reads the state that the replica holds now, without going through the actor of the machine: the
   * state is immutable, so any thread can read it. A read is not ordered after the watches that the
   * caller registered before it: an entry applied in between reaches the watch only if the watch
   * was already registered on the actor.
   */
  private <T> ActorFuture<T> read(final Function<StoreState, T> reader) {
    final var unavailable = unavailable();
    if (unavailable != null) {
      return CompletableActorFuture.completedExceptionally(unavailable);
    }
    try {
      return CompletableActorFuture.completed(reader.apply(machine.state()));
    } catch (final ClusterMetadataStoreException e) {
      return CompletableActorFuture.completedExceptionally(e);
    }
  }

  /** A watch on a view that stalled would only end at once, whereas the API throws. */
  private void requireWatchable() {
    final var unavailable = unavailable();
    if (unavailable != null) {
      throw unavailable;
    }
  }

  /** Why the view cannot be read or watched, or null if it can. */
  private @Nullable ClusterMetadataStoreException unavailable() {
    if (machine.isClosed()) {
      return new StoreClosedException(
          "Expected the cluster metadata store to be open, but it is closed");
    }
    return machine.stalled();
  }
}
