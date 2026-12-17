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
import java.time.Clock;
import java.time.Duration;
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
  private final Duration pollInterval;
  private final Clock clock;
  private final Sleeper sleeper;

  public IlmControl(
      final ElasticsearchClient client, final Retrier retrier, final MigratorSettings settings) {
    this(client, retrier, settings.ilmTimeout(), POLL_INTERVAL, Clock.systemUTC(), Sleeper.real());
  }

  IlmControl(
      final ElasticsearchClient client,
      final Retrier retrier,
      final Duration timeout,
      final Duration pollInterval,
      final Clock clock,
      final Sleeper sleeper) {
    this.client = client;
    this.retrier = retrier;
    this.timeout = timeout;
    this.pollInterval = pollInterval;
    this.clock = clock;
    this.sleeper = sleeper;
  }

  /**
   * Stops ILM.
   *
   * @return whether ILM is {@code STOPPED} within the bound
   */
  public boolean stop() throws IOException {
    retrier.call("stop ILM", () -> client.ilm().stop());
    return await(LifecycleOperationMode.Stopped);
  }

  /**
   * Starts ILM.
   *
   * @return whether ILM is {@code RUNNING} within the bound
   */
  public boolean start() throws IOException {
    retrier.call("start ILM", () -> client.ilm().start());
    return await(LifecycleOperationMode.Running);
  }

  private boolean await(final LifecycleOperationMode target) throws IOException {
    final var deadline = clock.instant().plus(timeout);
    while (true) {
      final var mode = retrier.call("read the ILM status", () -> client.ilm().getStatus());
      if (mode.operationMode() == target) {
        return true;
      }
      if (!clock.instant().isBefore(deadline)) {
        LOG.error("ILM is {} and not {} after {}", mode.operationMode(), target, timeout);
        return false;
      }
      LOG.info("ILM is {}, waiting for {}", mode.operationMode(), target);
      sleeper.sleep(pollInterval);
    }
  }
}
