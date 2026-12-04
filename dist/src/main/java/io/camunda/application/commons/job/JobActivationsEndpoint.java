/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.job;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.boot.actuate.endpoint.Access;
import org.springframework.boot.actuate.endpoint.annotation.DeleteOperation;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.boot.actuate.endpoint.web.annotation.WebEndpoint;
import org.springframework.util.MimeTypeUtils;

/**
 * An actuator endpoint to cancel the pending long-polling job activation requests of the REST
 * gateway.
 *
 * <p>The REST gateway can't detect reliably that a client closed the connection of a pending
 * long-polling request, for example if a proxy sits in between. Such a request can still activate
 * jobs, which then never reach a worker. Callers which know that their clients are gone, like
 * Camunda Process Test between two test cases, use this endpoint to release these requests. Clients
 * which are still connected receive an error and retry. Requests which already received jobs from
 * some partitions are completed instead, so these jobs are not lost.
 *
 * <p>Limitations:
 *
 * <ul>
 *   <li>Only the long-polling requests of the gateway which receives the call are cancelled. With
 *       several gateways, the endpoint must be called on each of them.
 *   <li>Only REST requests are affected in practice: the gRPC gateway detects closed HTTP/2
 *       connections and cancels their requests by itself.
 *   <li>Requests which reach the gateway after the call, for example polls already in transit, are
 *       not cancelled.
 * </ul>
 *
 * <p>The endpoint is disabled by default, as it disrupts all connected workers. Enable it with
 * {@code management.endpoint.jobActivations.access=unrestricted} (or the environment variable
 * {@code MANAGEMENT_ENDPOINT_JOBACTIVATIONS_ACCESS=unrestricted}). It is registered by {@link
 * HttpJobHandlerConfiguration}, so it only exists if the REST gateway is enabled.
 *
 * <p>Like the other actuators, the endpoint requires no authentication: anyone who can reach the
 * management port can cancel the requests of all clients, across all tenants. Only enable it if the
 * management port is reachable from trusted networks only, as in test environments.
 */
@WebEndpoint(id = "jobActivations", defaultAccess = Access.NONE)
public final class JobActivationsEndpoint {

  private static final Duration CANCEL_TIMEOUT = Duration.ofSeconds(10);

  private final Service service;
  private final Duration cancelTimeout;

  public JobActivationsEndpoint(final Service service) {
    this(service, CANCEL_TIMEOUT);
  }

  JobActivationsEndpoint(final Service service, final Duration cancelTimeout) {
    this.service = Objects.requireNonNull(service, "must specify a job activations service");
    this.cancelTimeout = cancelTimeout;
  }

  /**
   * DELETE /actuator/jobActivations - cancels all pending long-polling job activation requests of
   * this gateway.
   *
   * <pre>{@code
   * curl -X DELETE "http://0.0.0.0:9600/actuator/jobActivations"
   * {"cancelledRequests":1}
   * }</pre>
   *
   * @return 200 and the number of cancelled requests, or 500 if the requests couldn't be cancelled
   *     within the timeout; on a timeout, the requests may still be cancelled afterwards
   */
  @DeleteOperation
  public WebEndpointResponse<?> cancelAll() {
    try {
      final int cancelledRequests =
          service.cancelAll().get(cancelTimeout.toMillis(), TimeUnit.MILLISECONDS);
      return new WebEndpointResponse<>(
          new CancelResponse(cancelledRequests), 200, MimeTypeUtils.APPLICATION_JSON);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      return failure("interrupted while waiting for the cancellation");
    } catch (final ExecutionException e) {
      return failure(String.valueOf(e.getCause().getMessage()));
    } catch (final TimeoutException e) {
      return failure(
          "timed out after %s; the requests may still be cancelled afterwards"
              .formatted(cancelTimeout));
    }
  }

  private static WebEndpointResponse<?> failure(final String reason) {
    return new WebEndpointResponse<>(
        Map.of("message", "Failed to cancel the pending job activation requests: " + reason),
        500,
        MimeTypeUtils.APPLICATION_JSON);
  }

  /** Cancels the pending job activation requests. */
  @FunctionalInterface
  public interface Service {

    /**
     * @return a future completed with the number of cancelled requests, once they are cancelled
     */
    CompletableFuture<Integer> cancelAll();
  }

  public record CancelResponse(int cancelledRequests) {}
}
