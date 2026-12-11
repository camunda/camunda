/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log.routing;

import io.atomix.cluster.messaging.ClusterCommunicationService;
import io.camunda.zeebe.metadata.store.api.Batch;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException;
import io.camunda.zeebe.metadata.store.api.ClusterMetadataStoreException.WriteFailedException;
import io.camunda.zeebe.metadata.store.api.Namespace;
import io.camunda.zeebe.metadata.store.log.routing.WriteMessages.WriteResponse;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;

/**
 * The place where a broker handles the write requests that reach it. Every broker registers one,
 * because a sender may reach any of them while the leader changes. A broker that is not the leader
 * of the system partition does not call the handler: it answers that it is not the leader, and the
 * sender looks for the leader again.
 */
public final class WriteRequestReceiver implements AutoCloseable {

  /** The subject of the write requests, in the cluster communication of the system partition. */
  static final String SUBJECT = "meta-store-write";

  private final ClusterCommunicationService communication;

  private WriteRequestReceiver(final ClusterCommunicationService communication) {
    this.communication = communication;
  }

  /**
   * Registers the handler for the write requests that this broker receives.
   *
   * @param isLeader whether this broker is the leader of the system partition right now
   * @param handler called on the leader only; a {@link ClusterMetadataStoreException} that it fails
   *     with is answered as it is, any other failure as a {@link WriteFailedException}
   */
  public static WriteRequestReceiver register(
      final ClusterCommunicationService communication,
      final BooleanSupplier isLeader,
      final WriteHandler handler) {
    communication.<WriteMessages.WriteRequest, WriteResponse>replyTo(
        SUBJECT,
        WriteMessages::decodeRequest,
        request -> {
          if (!isLeader.getAsBoolean()) {
            return CompletableFuture.completedFuture(new WriteResponse.NotLeader());
          }
          final CompletableFuture<Void> written;
          try {
            written =
                switch (request) {
                  case final WriteMessages.WriteRequest.Batched batched ->
                      handler.write(batched.batch());
                  case final WriteMessages.WriteRequest.DeleteNamespace delete ->
                      handler.deleteNamespace(delete.namespace());
                };
          } catch (final RuntimeException e) {
            // a handler that throws is answered like one that fails, not left to the transport
            return CompletableFuture.completedFuture(new WriteResponse.Failed(asStoreException(e)));
          }
          return written
              .<WriteResponse>thenApply(ignored -> new WriteResponse.Written())
              .exceptionally(error -> new WriteResponse.Failed(asStoreException(error)));
        },
        WriteMessages::encode);
    return new WriteRequestReceiver(communication);
  }

  /** Stops handling write requests. */
  @Override
  public void close() {
    communication.unsubscribe(SUBJECT);
  }

  private static ClusterMetadataStoreException asStoreException(final Throwable error) {
    final var cause =
        error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
    if (cause instanceof final ClusterMetadataStoreException storeError) {
      return storeError;
    }
    return new WriteFailedException(
        "Expected the write to be committed, but it failed: " + cause.getMessage(), cause);
  }

  /** What the leader does with a batch; it completes when the batch is committed or fails. */
  @FunctionalInterface
  public interface WriteHandler {
    CompletableFuture<Void> write(Batch batch);

    /**
     * Deletes the namespace with all its keys. The leader evaluates it apart from the batches;
     * until a handler does, the request fails.
     */
    default CompletableFuture<Void> deleteNamespace(final Namespace namespace) {
      return CompletableFuture.failedFuture(
          new WriteFailedException(
              "Expected the leader to delete the namespace %s, but it does not handle that yet"
                  .formatted(namespace)));
    }
  }
}
