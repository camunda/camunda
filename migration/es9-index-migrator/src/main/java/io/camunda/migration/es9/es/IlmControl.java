/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.LifecycleOperationMode;
import io.camunda.migration.es9.MigratorSettings;
import java.io.IOException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.Callable;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Stops and starts index lifecycle management, so that ILM cannot delete a dated index in the
 * middle of its copy. Each call waits for the target mode, {@code STOPPING} is not enough, within
 * the bound of the settings.
 */
@NullMarked
public final class IlmControl {

  private static final Logger LOG = LoggerFactory.getLogger(IlmControl.class);
  private static final Duration POLL_INTERVAL = Duration.ofSeconds(1);

  private final ElasticsearchClient client;
  private final Retrier retrier;
  private final Duration timeout;
  private final Waiter waiter;

  public IlmControl(
      final ElasticsearchClient client, final Retrier retrier, final MigratorSettings settings) {
    this(client, retrier, settings.ilmTimeout(), Waiter.real(POLL_INTERVAL));
  }

  IlmControl(
      final ElasticsearchClient client,
      final Retrier retrier,
      final Duration timeout,
      final Waiter waiter) {
    this.client = client;
    this.retrier = retrier;
    this.timeout = timeout;
    this.waiter = waiter;
  }

  /**
   * Stops ILM.
   *
   * @return whether ILM is {@code STOPPED} within the bound, and false at once when Elasticsearch
   *     answers with a client error that no retry can change, such as a missing privilege
   */
  public boolean stop() throws IOException {
    return accepted("stop ILM", () -> client.ilm().stop()) && await(LifecycleOperationMode.Stopped);
  }

  /**
   * Starts ILM.
   *
   * @return whether ILM is {@code RUNNING} within the bound, and false at once when Elasticsearch
   *     answers with a client error that no retry can change, such as a missing privilege
   */
  public boolean start() throws IOException {
    return accepted("start ILM", () -> client.ilm().start())
        && await(LifecycleOperationMode.Running);
  }

  private boolean accepted(final String operation, final Callable<?> request) throws IOException {
    try {
      retrier.call(operation, request);
      return true;
    } catch (final IOException | RuntimeException e) {
      if (!Retrier.isNonRetryableClientError(e)) {
        throw e;
      }
      LOG.error("Elasticsearch rejected the request to {}", operation, e);
      return false;
    }
  }

  private boolean await(final LifecycleOperationMode target) throws IOException {
    final Optional<String> pending;
    try {
      pending =
          waiter.await(
              timeout,
              () -> {
                final var mode =
                    retrier
                        .call("read the ILM status", () -> client.ilm().getStatus())
                        .operationMode();
                return mode == target ? Optional.empty() : Optional.of("ILM is " + mode);
              });
    } catch (final IOException | RuntimeException e) {
      if (!Retrier.isNonRetryableClientError(e)) {
        throw e;
      }
      LOG.error("Elasticsearch rejected the request to read the ILM status", e);
      return false;
    }
    pending.ifPresent(reason -> LOG.error("{}, not {}, after {}", reason, target, timeout));
    return pending.isEmpty();
  }
}
