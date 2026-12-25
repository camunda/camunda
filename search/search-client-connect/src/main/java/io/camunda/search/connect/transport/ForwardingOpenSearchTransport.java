/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.connect.transport;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import org.jspecify.annotations.Nullable;
import org.opensearch.client.json.JsonpMapper;
import org.opensearch.client.transport.Endpoint;
import org.opensearch.client.transport.OpenSearchTransport;
import org.opensearch.client.transport.TransportOptions;

/** Sends each request through the transport that is current when the request starts. */
public final class ForwardingOpenSearchTransport implements OpenSearchTransport {

  private final TransportLeases<OpenSearchTransport> leases;

  public ForwardingOpenSearchTransport(final TransportLeases<OpenSearchTransport> leases) {
    this.leases = leases;
  }

  @Override
  public <RequestT, ResponseT, ErrorT> ResponseT performRequest(
      final RequestT request,
      final Endpoint<RequestT, ResponseT, ErrorT> endpoint,
      final @Nullable TransportOptions options)
      throws IOException {
    try (final var lease = leases.acquire()) {
      return lease.transport().performRequest(request, endpoint, options);
    }
  }

  @Override
  public <RequestT, ResponseT, ErrorT> CompletableFuture<ResponseT> performRequestAsync(
      final RequestT request,
      final Endpoint<RequestT, ResponseT, ErrorT> endpoint,
      final @Nullable TransportOptions options) {
    final var lease = leases.acquire();
    final CompletableFuture<ResponseT> response;
    try {
      response = lease.transport().performRequestAsync(request, endpoint, options);
    } catch (final RuntimeException | Error e) {
      lease.close();
      throw e;
    }
    // the caller gets the transport's own future, so that cancelling it cancels the request
    response.whenComplete((result, failure) -> lease.close());
    return response;
  }

  @Override
  public JsonpMapper jsonpMapper() {
    try (final var lease = leases.acquire()) {
      return lease.transport().jsonpMapper();
    }
  }

  @Override
  public TransportOptions options() {
    try (final var lease = leases.acquire()) {
      return lease.transport().options();
    }
  }

  @Override
  public void close() {
    leases.close();
  }
}
