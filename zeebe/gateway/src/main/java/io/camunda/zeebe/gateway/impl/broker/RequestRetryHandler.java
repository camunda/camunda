/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.broker;

import io.camunda.zeebe.broker.client.api.BrokerClient;
import io.camunda.zeebe.broker.client.api.BrokerClientException;
import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.BrokerErrorException;
import io.camunda.zeebe.broker.client.api.BrokerResponseConsumer;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.client.api.NoTopologyAvailableException;
import io.camunda.zeebe.broker.client.api.PartitionInRecoveryException;
import io.camunda.zeebe.broker.client.api.RequestDispatchStrategy;
import io.camunda.zeebe.broker.client.api.RequestRetriesExhaustedException;
import io.camunda.zeebe.broker.client.api.dto.BrokerRequest;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupConfiguration;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Context;
import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * When a requests to a partition fails, request will be retried with a different partition until
 * all partitions are tried. The request is retried only for specific errors such as connection
 * errors or resource exhausted errors. The request is not retried for time outs.
 *
 * <p>Use carefully! Only certain requests can be retried on other partitions, and this class will
 * overwrite the specific partition previously assigned to a request!
 */
public final class RequestRetryHandler {
  private static final Logger LOGGER = LoggerFactory.getLogger(RequestRetryHandler.class);

  private final RequestDispatchStrategy dispatchStrategy;
  private final BrokerClient brokerClient;
  private final BrokerTopologyManager topologyManager;

  public RequestRetryHandler(
      final BrokerClient brokerClient, final BrokerTopologyManager topologyManager) {
    this(brokerClient, topologyManager, RequestDispatchStrategy.roundRobin());
  }

  public RequestRetryHandler(
      final BrokerClient brokerClient,
      final BrokerTopologyManager topologyManager,
      final RequestDispatchStrategy dispatchStrategy) {
    this.brokerClient = brokerClient;
    this.topologyManager = topologyManager;
    this.dispatchStrategy = dispatchStrategy;
  }

  public <BrokerResponseT> void sendRequest(
      final BrokerRequest<BrokerResponseT> request,
      final BrokerResponseConsumer<BrokerResponseT> responseConsumer,
      final Consumer<Throwable> throwableConsumer) {
    sendRequestInternal(
        request,
        brokerClient::sendRequest,
        brokerClient::sendRequestWithRetry,
        responseConsumer,
        throwableConsumer);
  }

  public <BrokerResponseT> void sendRequest(
      final BrokerRequest<BrokerResponseT> request,
      final BrokerResponseConsumer<BrokerResponseT> responseConsumer,
      final Consumer<Throwable> throwableConsumer,
      final Duration requestTimeout) {
    sendRequestInternal(
        request,
        r -> brokerClient.sendRequest(r, requestTimeout),
        r -> brokerClient.sendRequestWithRetry(r, requestTimeout),
        responseConsumer,
        throwableConsumer);
  }

  /**
   * Like {@link #sendRequest(BrokerRequest, BrokerResponseConsumer, Consumer, Duration)}, but asks
   * for the timeout before each attempt, so a request with an absolute deadline does not wait
   * longer on a retry than on its first attempt.
   */
  public <BrokerResponseT> void sendRequest(
      final BrokerRequest<BrokerResponseT> request,
      final BrokerResponseConsumer<BrokerResponseT> responseConsumer,
      final Consumer<Throwable> throwableConsumer,
      final Supplier<Duration> requestTimeout) {
    sendRequestInternal(
        request,
        r -> brokerClient.sendRequest(r, requestTimeout.get()),
        r -> brokerClient.sendRequestWithRetry(r, requestTimeout.get()),
        responseConsumer,
        throwableConsumer);
  }

  private <BrokerResponseT> void sendRequestInternal(
      final BrokerRequest<BrokerResponseT> request,
      final Function<
              BrokerRequest<BrokerResponseT>, CompletableFuture<BrokerResponse<BrokerResponseT>>>
          requestSender,
      final Function<
              BrokerRequest<BrokerResponseT>, CompletableFuture<BrokerResponse<BrokerResponseT>>>
          fixedPartitionRequestSender,
      final BrokerResponseConsumer<BrokerResponseT> responseConsumer,
      final Consumer<Throwable> throwableConsumer) {
    final var topology = topologyManager.getTopology(request.getPartitionGroup());
    if (topology == null || topology.getPartitionsCount() == 0) {
      throwableConsumer.accept(new NoTopologyAvailableException());
      return;
    }

    // When the request specifies its own dispatch strategy (e.g., hash-based routing for business
    // ID or correlation key), we must respect that strategy and send the request to that specific
    // partition. Retrying on other partitions would violate the routing guarantee needed for
    // per-partition uniqueness validation.
    final var requestStrategy = request.requestDispatchStrategy();
    if (requestStrategy.isPresent()) {
      sendRequestToFixedPartition(
          request,
          fixedPartitionRequestSender,
          requestStrategy.get(),
          responseConsumer,
          throwableConsumer);
      return;
    }

    // Retries run on the broker client's actor thread, which has no OTel context. Capture the
    // caller's context once so retry attempts stay under the same gateway span.
    final var traceContext = Span.current().getSpanContext().isSampled() ? Context.current() : null;
    final var tracedSender =
        traceContext == null
            ? requestSender
            : (Function<
                    BrokerRequest<BrokerResponseT>,
                    CompletableFuture<BrokerResponse<BrokerResponseT>>>)
                r -> {
                  try (final var ignored = traceContext.makeCurrent()) {
                    return requestSender.apply(r);
                  }
                };

    sendRequestWithRetry(
        request,
        tracedSender,
        topology.getPartitionsCount(),
        new HashSet<>(),
        responseConsumer,
        throwableConsumer,
        new ArrayList<>());
  }

  /**
   * Sends a request to a fixed partition determined by the given dispatch strategy, without
   * retrying on other partitions (a leader mismatch is still resent to the partition's new leader).
   * This is used when the request must be routed to a specific partition (e.g., based on a business
   * ID or correlation key hash) to preserve routing guarantees.
   */
  private <BrokerResponseT> void sendRequestToFixedPartition(
      final BrokerRequest<BrokerResponseT> request,
      final Function<
              BrokerRequest<BrokerResponseT>, CompletableFuture<BrokerResponse<BrokerResponseT>>>
          requestSender,
      final RequestDispatchStrategy strategy,
      final BrokerResponseConsumer<BrokerResponseT> responseConsumer,
      final Consumer<Throwable> throwableConsumer) {
    try {
      request.setPartitionId(
          strategy.determinePartition(topologyManager, request.getPartitionGroup()));
    } catch (final Exception e) {
      throwableConsumer.accept(e);
      return;
    }
    requestSender
        .apply(request)
        .whenComplete(
            (response, error) -> {
              if (error == null) {
                acceptBrokerResponse(response, responseConsumer, throwableConsumer);
              } else {
                throwableConsumer.accept(error);
              }
            });
  }

  private <BrokerResponseT> void sendRequestWithRetry(
      final BrokerRequest<BrokerResponseT> request,
      final Function<
              BrokerRequest<BrokerResponseT>, CompletableFuture<BrokerResponse<BrokerResponseT>>>
          requestSender,
      final int partitionCount,
      final Set<Integer> triedPartitions,
      final BrokerResponseConsumer<BrokerResponseT> responseConsumer,
      final Consumer<Throwable> throwableConsumer,
      final Collection<Throwable> errors) {

    final int partitionId =
        determineNextPartition(triedPartitions, partitionCount, request.getPartitionGroup());
    if (partitionId == BrokerClusterState.PARTITION_ID_NULL) {
      final var recoveringPartition =
          findRecoveringPartition(triedPartitions, request.getPartitionGroup());
      final BrokerClientException exception =
          recoveringPartition.isPresent()
              ? new PartitionInRecoveryException(recoveringPartition.getAsInt())
              : new RequestRetriesExhaustedException();
      errors.forEach(exception::addSuppressed);
      throwableConsumer.accept(exception);
      return;
    }

    triedPartitions.add(partitionId);
    request.setPartitionId(partitionId);
    requestSender
        .apply(request)
        .whenComplete(
            (response, error) -> {
              if (error == null && response.isResponse()) {
                responseConsumer.accept(response.getKey(), response.getResponse());
              } else if (shouldRetryWithNextPartition(response, error)) {
                final var cause = toException(response, error);
                LOGGER.trace("Failed to create process on partition {}", partitionId, cause);
                errors.add(cause);
                sendRequestWithRetry(
                    request,
                    requestSender,
                    partitionCount,
                    triedPartitions,
                    responseConsumer,
                    throwableConsumer,
                    errors);
              } else {
                throwableConsumer.accept(toException(response, error));
              }
            });
  }

  /**
   * Determines the next partition to try using the dispatch strategy, skipping partitions that have
   * already been tried. Uses the dispatch strategy (round-robin) for each attempt so that
   * concurrent retries scatter across partitions instead of all cascading to the same next
   * partition.
   */
  private int determineNextPartition(
      final Set<Integer> triedPartitions, final int partitionCount, final String partitionGroup) {
    final var seen = new HashSet<Integer>();
    for (int i = 0; i < partitionCount; i++) {
      final int partition = dispatchStrategy.determinePartition(topologyManager, partitionGroup);
      if (partition == BrokerClusterState.PARTITION_ID_NULL) {
        return BrokerClusterState.PARTITION_ID_NULL;
      }
      if (!triedPartitions.contains(partition)) {
        return partition;
      }
      if (!seen.add(partition)) {
        // The strategy is cycling over partitions we've already tried; stop early.
        return BrokerClusterState.PARTITION_ID_NULL;
      }
    }
    return BrokerClusterState.PARTITION_ID_NULL;
  }

  /**
   * Finds a partition that the request was not tried on because it has no leader while its replicas
   * recover. The dispatch strategy skips leaderless partitions, so without this a tenant in
   * recovery would be reported as exhausted retries, the back pressure error. Like the dispatch
   * strategy, it only considers partitions the routing state accepts requests on, if it is known.
   */
  private OptionalInt findRecoveringPartition(
      final Set<Integer> triedPartitions, final String partitionGroup) {
    final var topology = topologyManager.getTopology(partitionGroup);
    final var routablePartitions =
        Optional.ofNullable(
                topologyManager.getClusterConfiguration().partitionGroup(partitionGroup))
            .flatMap(PartitionGroupConfiguration::routingState)
            .map(routingState -> routingState.requestHandling().activePartitions());
    for (final int partitionId : topology.getPartitions()) {
      if (triedPartitions.contains(partitionId)
          || topology.getLeaderForPartition(partitionId) != null
          || !routablePartitions.map(active -> active.contains(partitionId)).orElse(true)) {
        continue;
      }
      final var inactiveNodes = topology.getInactiveNodesForPartition(partitionId);
      if (topologyManager.isAnyRecovering(partitionGroup, inactiveNodes)) {
        return OptionalInt.of(partitionId);
      }
    }
    return OptionalInt.empty();
  }

  private boolean shouldRetryWithNextPartition(final Throwable error) {
    if (error instanceof ConnectException) {
      return true;
    } else if (error instanceof BrokerErrorException) {
      final ErrorCode code = ((BrokerErrorException) error).getError().getCode();
      return code == ErrorCode.PARTITION_LEADER_MISMATCH || code == ErrorCode.RESOURCE_EXHAUSTED;
    }
    return false;
  }

  private boolean shouldRetryWithNextPartition(
      final BrokerResponse<?> response, final Throwable error) {
    if (error != null) {
      return shouldRetryWithNextPartition(error);
    }

    if (response.isError()) {
      final ErrorCode code = response.getError().getCode();
      return code == ErrorCode.PARTITION_LEADER_MISMATCH || code == ErrorCode.RESOURCE_EXHAUSTED;
    }

    return false;
  }

  private <BrokerResponseT> void acceptBrokerResponse(
      final BrokerResponse<BrokerResponseT> response,
      final BrokerResponseConsumer<BrokerResponseT> responseConsumer,
      final Consumer<Throwable> throwableConsumer) {
    if (response.isResponse()) {
      responseConsumer.accept(response.getKey(), response.getResponse());
    } else {
      throwableConsumer.accept(response.toException());
    }
  }

  private Throwable toException(final BrokerResponse<?> response, final Throwable error) {
    return error == null ? response.toException() : error;
  }
}
