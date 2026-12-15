/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.client.impl;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.client.api.BrokerClientException;
import io.camunda.zeebe.broker.client.api.BrokerClientMetricsDoc.AdditionalErrorCodes;
import io.camunda.zeebe.broker.client.api.BrokerClientRequestMetrics;
import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.BrokerResponseException;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.client.api.NoTopologyAvailableException;
import io.camunda.zeebe.broker.client.api.PartitionInRecoveryException;
import io.camunda.zeebe.broker.client.api.PartitionInactiveException;
import io.camunda.zeebe.broker.client.api.PartitionNotFoundException;
import io.camunda.zeebe.broker.client.api.RequestDispatchStrategy;
import io.camunda.zeebe.broker.client.api.dto.BrokerRequest;
import io.camunda.zeebe.broker.client.api.dto.BrokerResponse;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.camunda.zeebe.protocol.record.MessageHeaderDecoder;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.transport.ClientRequest;
import io.camunda.zeebe.transport.ClientTransport;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.propagation.TextMapSetter;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

final class BrokerRequestManager extends Actor {

  private static final TransportRequestSender SENDER_WITH_RETRY =
      // annotations required: `@Nullable` is not inferred implicitly from lambda
      (ClientTransport transport,
          Supplier<@Nullable String> nodeAddressSupplier,
          ClientRequest request,
          Duration timeout) ->
          transport.sendRequestWithRetry(
              nodeAddressSupplier, BrokerRequestManager::responseValidation, request, timeout);
  private static final TransportRequestSender SENDER_WITHOUT_RETRY = ClientTransport::sendRequest;
  private static final String SPAN_NAME_PREFIX = "camunda.broker_client ";
  private static final AttributeKey<String> PHYSICAL_TENANT_ID =
      AttributeKey.stringKey("camunda.physical_tenant.id");
  private static final AttributeKey<Long> PARTITION_ID =
      AttributeKey.longKey("camunda.partition.id");
  private static final AttributeKey<String> BROKER_ID = AttributeKey.stringKey("camunda.broker.id");
  private static final AttributeKey<String> VALUE_TYPE =
      AttributeKey.stringKey("camunda.value_type");
  private static final AttributeKey<String> INTENT = AttributeKey.stringKey("camunda.intent");
  private static final AttributeKey<String> ERROR_CODE =
      AttributeKey.stringKey("camunda.error.code");
  private static final AttributeKey<String> REJECTION_TYPE =
      AttributeKey.stringKey("camunda.rejection.type");
  // Only the traceparent crosses the internal hop; the tracestate carries vendor data that the
  // broker does not need, and a field for it would cost every untraced request.
  private static final TextMapSetter<BrokerRequest<?>> TRACEPARENT_SETTER =
      (request, key, value) -> {
        if (request != null && "traceparent".equals(key)) {
          request.setTraceContext(value);
        }
      };
  private final ClientTransport clientTransport;
  private final RequestDispatchStrategy dispatchStrategy;
  private final BrokerTopologyManager topologyManager;
  private final Duration requestTimeout;
  private final BrokerClientRequestMetrics metrics;
  private final Tracer tracer;
  private final Set<InFlightRequest<?>> inFlightRequests = new HashSet<>();
  private boolean closing;

  BrokerRequestManager(
      final ClientTransport clientTransport,
      final BrokerTopologyManager topologyManager,
      final RequestDispatchStrategy dispatchStrategy,
      final Duration requestTimeout,
      final BrokerClientRequestMetrics metrics,
      final OpenTelemetry openTelemetry) {
    this(
        clientTransport,
        topologyManager,
        dispatchStrategy,
        requestTimeout,
        metrics,
        openTelemetry,
        null);
  }

  BrokerRequestManager(
      final ClientTransport clientTransport,
      final BrokerTopologyManager topologyManager,
      final RequestDispatchStrategy dispatchStrategy,
      final Duration requestTimeout,
      final BrokerClientRequestMetrics metrics,
      final OpenTelemetry openTelemetry,
      final @Nullable String physicalTenantId) {
    super(
        physicalTenantId == null ? null : "BrokerRequestManager-" + physicalTenantId,
        null,
        physicalTenantId == null ? null : Map.of(ACTOR_PROP_PHYSICAL_TENANT, physicalTenantId));
    this.clientTransport = clientTransport;
    this.dispatchStrategy = dispatchStrategy;
    this.topologyManager = topologyManager;
    this.requestTimeout = requestTimeout;
    this.metrics = metrics;
    tracer = openTelemetry.getTracer("io.camunda.zeebe.broker.client");
  }

  @Override
  protected void onActorClosing() {
    final List<InFlightRequest<?>> pending;
    synchronized (inFlightRequests) {
      closing = true;
      pending = List.copyOf(inFlightRequests);
      inFlightRequests.clear();
    }
    if (!pending.isEmpty()) {
      final var error = retiredException();
      for (final var inFlight : pending) {
        finishWithError(inFlight, error, null);
      }
    }
  }

  private static boolean responseValidation(final DirectBuffer responseContent) {
    final ErrorResponseHandler errorHandler = new ErrorResponseHandler();
    final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    headerDecoder.wrap(responseContent, 0);

    if (errorHandler.handlesResponse(headerDecoder)) {
      errorHandler.wrap(
          responseContent,
          headerDecoder.encodedLength(),
          headerDecoder.blockLength(),
          headerDecoder.version());

      final ErrorCode errorCode = errorHandler.getErrorCode();
      // we only want to retry partition leader mismatch all other errors
      // should be directly returned
      return errorCode != ErrorCode.PARTITION_LEADER_MISMATCH;
    } else {
      return true;
    }
  }

  <T> CompletableFuture<BrokerResponse<T>> sendRequestWithRetry(final BrokerRequest<T> request) {
    return sendRequestWithRetry(request, requestTimeout);
  }

  <T> CompletableFuture<BrokerResponse<T>> sendRequest(final BrokerRequest<T> request) {
    return sendRequest(request, requestTimeout);
  }

  <T> CompletableFuture<BrokerResponse<T>> sendRequest(
      final BrokerRequest<T> request, final Duration timeout) {
    return sendRequestInternal(request, SENDER_WITHOUT_RETRY, timeout);
  }

  <T> CompletableFuture<BrokerResponse<T>> sendRequestWithRetry(
      final BrokerRequest<T> request, final Duration requestTimeout) {
    return sendRequestInternal(request, SENDER_WITH_RETRY, requestTimeout);
  }

  private <T> CompletableFuture<BrokerResponse<T>> sendRequestInternal(
      final BrokerRequest<T> request,
      final TransportRequestSender sender,
      final Duration requestTimeout) {
    if (!request.hasPartitionGroup()) {
      throw missingPartitionGroupException(request);
    }
    final CompletableFuture<BrokerResponse<T>> responseFuture = new CompletableFuture<>();
    // The broker client only continues traces and never starts one: requests of untraced callers
    // create no span, and clear any trace context from an earlier attempt on a reused request.
    final @Nullable Span span;
    if (!Span.current().getSpanContext().isSampled()) {
      request.setTraceContext(null);
      request.serializeValue();
      span = null;
    } else {
      final var requestType = request.getType();
      final int separator = requestType.indexOf('#');
      final var spanBuilder =
          tracer
              .spanBuilder(
                  SPAN_NAME_PREFIX + (separator >= 0 ? requestType.replace('#', ' ') : requestType))
              .setSpanKind(SpanKind.CLIENT)
              .setParent(Context.current());
      final var physicalTenantId = request.getPartitionGroup();
      if (physicalTenantId != null) {
        spanBuilder.setAttribute(PHYSICAL_TENANT_ID, physicalTenantId);
      }
      if (separator > 0 && separator + 1 < requestType.length()) {
        spanBuilder
            .setAttribute(VALUE_TYPE, requestType.substring(0, separator))
            .setAttribute(INTENT, requestType.substring(separator + 1));
      }
      span = spanBuilder.startSpan();
      try {
        // the context is lost when hopping to the actor, so it has to be captured on this thread
        if (span.getSpanContext().isSampled()) {
          W3CTraceContextPropagator.getInstance()
              .inject(Context.current().with(span), request, TRACEPARENT_SETTER);
        } else {
          request.setTraceContext(null);
        }
        request.serializeValue();
      } catch (final Throwable e) {
        span.recordException(e);
        span.setStatus(StatusCode.ERROR, e.getMessage());
        span.end();
        throw e;
      }
    }

    final var inFlight = new InFlightRequest<>(responseFuture, request, span);
    if (!registerInFlight(inFlight)) {
      finishWithError(inFlight, retiredException(), null);
      return responseFuture;
    }
    try {
      actor.run(() -> sendRequestInternal(inFlight, sender, requestTimeout));
    } catch (final RuntimeException e) {
      completeWithError(inFlight, e, null);
    }
    return responseFuture;
  }

  private boolean registerInFlight(final InFlightRequest<?> inFlight) {
    synchronized (inFlightRequests) {
      if (closing || isActorClosed()) {
        return false;
      }
      inFlightRequests.add(inFlight);
      return true;
    }
  }

  private boolean unregisterInFlight(final InFlightRequest<?> inFlight) {
    synchronized (inFlightRequests) {
      return inFlightRequests.remove(inFlight);
    }
  }

  private static BrokerClientException retiredException() {
    return new BrokerClientException(
        "Broker request manager retired before completing the request");
  }

  private <T> void completeWithResponse(
      final InFlightRequest<T> inFlight,
      final BrokerResponse<T> response,
      final @Nullable BrokerMemberId brokerId) {
    if (!unregisterInFlight(inFlight)) {
      return;
    }
    if (inFlight.span() != null) {
      endSpan(inFlight.span(), inFlight.request(), brokerId, response, null);
    }
    inFlight.returnFuture().complete(response);
  }

  private <T> void completeWithError(
      final InFlightRequest<T> inFlight,
      final Throwable error,
      final @Nullable BrokerMemberId brokerId) {
    if (!unregisterInFlight(inFlight)) {
      return;
    }
    finishWithError(inFlight, error, brokerId);
  }

  private <T> void finishWithError(
      final InFlightRequest<T> inFlight,
      final Throwable error,
      final @Nullable BrokerMemberId brokerId) {
    if (inFlight.span() != null) {
      endSpan(inFlight.span(), inFlight.request(), brokerId, null, error);
    }
    inFlight.returnFuture().completeExceptionally(error);
  }

  private <T> void endSpan(
      final Span span,
      final BrokerRequest<T> request,
      final @Nullable BrokerMemberId brokerId,
      final @Nullable BrokerResponse<T> response,
      final @Nullable Throwable error) {
    try {
      final int partitionId = request.getPartitionId();
      if (partitionId >= Protocol.START_PARTITION_ID
          && partitionId <= Protocol.MAXIMUM_PARTITIONS) {
        span.setAttribute(PARTITION_ID, (long) partitionId);
      }
      if (brokerId != null) {
        span.setAttribute(BROKER_ID, brokerId.id());
      }

      if (error != null) {
        span.recordException(error);
        span.setStatus(StatusCode.ERROR, error.getMessage());
      } else if (response != null && response.isError()) {
        final var brokerError = response.getError();
        if (brokerError != null) {
          span.setAttribute(ERROR_CODE, brokerError.getCode().name());
          span.setStatus(StatusCode.ERROR, brokerError.getMessage());
        } else {
          span.setStatus(StatusCode.ERROR);
        }
      } else if (response != null && response.isRejection()) {
        final var rejection = response.getRejection();
        if (rejection != null) {
          span.setAttribute(REJECTION_TYPE, rejection.type().name());
        }
      }
    } finally {
      span.end();
    }
  }

  private <T> void sendRequestInternal(
      final InFlightRequest<T> inFlight,
      final TransportRequestSender sender,
      final Duration requestTimeout) {

    final var request = inFlight.request();
    final var partitionGroup = request.getPartitionGroup();
    if (partitionGroup == null) {
      completeWithError(inFlight, missingPartitionGroupException(request), null);
      return;
    }

    final BrokerAddressProvider nodeIdProvider;
    try {
      nodeIdProvider = determineBrokerNodeIdProvider(request, partitionGroup);
    } catch (final PartitionNotFoundException e) {
      completeWithError(inFlight, e, null);
      metrics.registerFailedRequest(
          request.getPartitionId(), request.getType(), AdditionalErrorCodes.PARTITION_NOT_FOUND);
      return;
    } catch (final NoTopologyAvailableException e) {
      completeWithError(inFlight, e, null);
      metrics.registerFailedRequest(
          request.getPartitionId(), request.getType(), AdditionalErrorCodes.NO_TOPOLOGY);
      return;
    } catch (final PartitionInactiveException e) {
      completeWithError(inFlight, e, null);
      metrics.registerFailedRequest(
          request.getPartitionId(), request.getType(), AdditionalErrorCodes.PARTITION_INACTIVE);
      return;
    } catch (final PartitionInRecoveryException e) {
      completeWithError(inFlight, e, null);
      metrics.registerFailedRequest(
          request.getPartitionId(), request.getType(), AdditionalErrorCodes.PARTITION_IN_RECOVERY);
      return;
    }

    final ActorFuture<DirectBuffer> responseFuture =
        sender.send(clientTransport, nodeIdProvider, request, requestTimeout);
    final long startTime = System.currentTimeMillis();

    actor.runOnCompletion(
        responseFuture,
        (final DirectBuffer clientResponse, final @Nullable Throwable error) -> {
          final var brokerId = nodeIdProvider.lastResolvedBrokerId();
          RequestResult result = null;
          try {
            if (error == null) {
              final BrokerResponse<T> response = request.getResponse(clientResponse);

              result = handleResponse(response, inFlight, brokerId);
              if (result.wasProcessed()) {
                final long elapsedTime = System.currentTimeMillis() - startTime;
                metrics.registerSuccessfulRequest(
                    request.getPartitionId(), request.getType(), elapsedTime);
                return;
              }
            } else {
              completeWithError(inFlight, error, brokerId);
            }
          } catch (final RuntimeException e) {
            completeWithError(inFlight, new BrokerResponseException(e), brokerId);
          }

          registerFailure(request, result, error);
        });
  }

  private <T> void registerFailure(
      final BrokerRequest<T> request,
      final @Nullable RequestResult result,
      final @Nullable Throwable error) {
    if (result != null && result.getErrorCode() == ErrorCode.RESOURCE_EXHAUSTED) {
      return;
    }

    final Enum<?> code;

    if (result != null && result.getErrorCode() != ErrorCode.NULL_VAL) {
      code = Objects.requireNonNullElse(result.getErrorCode(), AdditionalErrorCodes.UNKNOWN);
    } else if (error != null && error.getClass().equals(TimeoutException.class)) {
      code = AdditionalErrorCodes.TIMEOUT;
    } else {
      code = AdditionalErrorCodes.UNKNOWN;
    }

    metrics.registerFailedRequest(request.getPartitionId(), request.getType(), code);
  }

  /**
   * Returns a successful RequestResult, if the request was successfully processed or rejected.
   * Otherwise, it returns a RequestResult with the returned error code or with {@link
   * ErrorCode#NULL_VAL} if something unexpected occurred.
   */
  private <T> RequestResult handleResponse(
      final BrokerResponse<T> response,
      final InFlightRequest<T> inFlight,
      final @Nullable BrokerMemberId brokerId) {
    try {
      if (response.isResponse()) {
        completeWithResponse(inFlight, response, brokerId);
        return RequestResult.processed();
      } else if (response.isRejection()) {
        completeWithResponse(inFlight, response, brokerId);
        return RequestResult.processed();
      } else if (response.isError()) {
        completeWithResponse(inFlight, response, brokerId);
        final var error = response.getError();
        return RequestResult.failed(error == null ? ErrorCode.NULL_VAL : error.getCode());
      } else {
        completeWithError(inFlight, response.toException(), brokerId);
      }
    } catch (final RuntimeException e) {
      completeWithError(inFlight, new BrokerResponseException(e), brokerId);
    }

    return RequestResult.failed(ErrorCode.NULL_VAL);
  }

  private BrokerAddressProvider determineBrokerNodeIdProvider(
      final BrokerRequest<?> request, final String partitionGroup) {
    if (request.getBrokerId().isPresent()) {
      return BrokerAddressProvider.fixed(
          topologyManager, partitionGroup, clusterState -> request.getBrokerId().orElseThrow());
    } else if (request.addressesSpecificPartition()) {
      final BrokerClusterState topology = topologyManager.getTopology(partitionGroup);
      if (topology != null && !topology.getPartitions().contains(request.getPartitionId())) {
        throw new PartitionNotFoundException(request.getPartitionId());
      }
      throwIfPartitionUnavailable(
          partitionGroup, request.getPartitionId(), request.shouldRouteToRecovery());
      if (request.shouldRouteToRecovery()) {
        return BrokerAddressProvider.leaderOrAnyRecovery(
            topologyManager, new PartitionId(partitionGroup, request.getPartitionId()));
      }
      return BrokerAddressProvider.leader(
          topologyManager, partitionGroup, request.getPartitionId());
    } else if (request.requiresPartitionId()) {
      final var strategy = request.requestDispatchStrategy().orElse(dispatchStrategy);

      // select next partition id for request
      int partitionId = strategy.determinePartition(topologyManager, partitionGroup);
      if (partitionId == BrokerClusterState.PARTITION_ID_NULL) {
        // could happen if the topology is not set yet, let's just try with partition 0 but we
        // should find a better solution
        // https://github.com/zeebe-io/zeebe/issues/2013
        partitionId = Protocol.DEPLOYMENT_PARTITION;
      }
      request.setPartitionId(partitionId);

      throwIfPartitionUnavailable(partitionGroup, partitionId, request.shouldRouteToRecovery());

      return BrokerAddressProvider.leader(
          topologyManager, partitionGroup, request.getPartitionId());
    } else {
      // random broker of the request's partition group
      return BrokerAddressProvider.randomBroker(topologyManager, partitionGroup);
    }
  }

  private static IllegalStateException missingPartitionGroupException(
      final BrokerRequest<?> request) {
    return new IllegalStateException(
        "Cannot send request '%s': no partition group (physical tenant) was set. Requests are not implicitly routed to the default tenant; call setPartitionGroup explicitly, even when targeting the default tenant."
            .formatted(request.getType()));
  }

  private void throwIfPartitionUnavailable(
      final String partitionGroup, final int partitionId, final boolean recoveryRoutable) {
    final BrokerClusterState topology = topologyManager.getTopology(partitionGroup);
    if (topology == null) {
      throw new NoTopologyAvailableException();
    }

    final var inactiveNodes = topology.getInactiveNodesForPartition(partitionId);
    final var hasLeader = topology.getLeaderForPartition(partitionId) != null;
    if (hasLeader || inactiveNodes.isEmpty()) {
      return;
    }

    if (!topologyManager.isAnyRecovering(partitionGroup, inactiveNodes)) {
      throw new PartitionInactiveException(partitionId);
    }

    // Only recovery-routable requests can be served by a recovering partition
    if (!recoveryRoutable) {
      throw new PartitionInRecoveryException(partitionId);
    }
  }

  private static class RequestResult {
    private final boolean processed;
    private final @Nullable ErrorCode errorCode;

    RequestResult(final boolean processed, final @Nullable ErrorCode errorCode) {
      this.processed = processed;
      this.errorCode = errorCode;
    }

    boolean wasProcessed() {
      return processed;
    }

    public @Nullable ErrorCode getErrorCode() {
      return errorCode;
    }

    static RequestResult processed() {
      return new RequestResult(true, null);
    }

    static RequestResult failed(final ErrorCode code) {
      return new RequestResult(false, code);
    }
  }

  private record InFlightRequest<T>(
      CompletableFuture<BrokerResponse<T>> returnFuture,
      BrokerRequest<T> request,
      @Nullable Span span) {}

  private interface TransportRequestSender {

    ActorFuture<DirectBuffer> send(
        ClientTransport transport,
        Supplier<@Nullable String> nodeAddressSupplier,
        ClientRequest clientRequest,
        Duration timeout);
  }
}
