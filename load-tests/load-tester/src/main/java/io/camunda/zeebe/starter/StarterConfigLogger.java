/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.starter;

import io.camunda.client.spring.properties.MultiCamundaClientProperties;
import io.camunda.zeebe.config.ConfigSummary;
import io.camunda.zeebe.config.LoadTesterProperties;
import jakarta.annotation.PostConstruct;
import org.jspecify.annotations.NullMarked;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/**
 * Logs the effective configuration of the starter and its clients once, so that it can be compared
 * across load test runs.
 *
 * <p>{@link ProcessDeployer} depends on this bean: it blocks in its {@code @PostConstruct} until
 * the cluster is reachable, and the line must be logged before that, so that a starter that never
 * connects (wrong address, failing authentication) still shows what it was configured with.
 */
@Component
@Profile("starter")
@NullMarked
public class StarterConfigLogger {

  private final LoadTesterProperties properties;
  private final MultiCamundaClientProperties clients;

  public StarterConfigLogger(
      final LoadTesterProperties properties, final MultiCamundaClientProperties clients) {
    this.properties = properties;
    this.clients = clients;
  }

  @PostConstruct
  void logConfig() {
    ConfigSummary.logSafely(this::describe);
  }

  String describe() {
    final var starterCfg = properties.getStarter();
    return ConfigSummary.of("Starter config")
        .add("threads", starterCfg.getThreads())
        .add("maxInFlightRequests", starterCfg.getMaxInFlightRequests())
        .add("payloadPath", starterCfg.getPayloadPath())
        .add("durationLimit", starterCfg.getDurationLimit())
        .add("availabilityCheckInterval", properties.getMonitorDataAvailabilityInterval())
        .clients(clients)
        .toString();
  }
}
