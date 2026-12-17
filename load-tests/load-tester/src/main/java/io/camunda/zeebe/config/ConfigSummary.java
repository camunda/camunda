/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import io.camunda.client.spring.properties.CamundaClientJobWorkerProperties;
import io.camunda.client.spring.properties.CamundaClientProperties;
import io.camunda.client.spring.properties.MultiCamundaClientProperties;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Builds the one-line description of the effective configuration that the starter and the worker
 * log at startup, so that the values can be compared across load test runs.
 *
 * <p>The builder only ever prints what is added to it: there is no method that takes a secret, and
 * the client properties are read field by field instead of through {@code toString()}, so a field
 * added to a properties class later does not end up in the log by accident. Nothing here throws for
 * a missing value, and {@link #logSafely} contains any failure, because the description is logged
 * from a {@code @PostConstruct} method where an exception would abort the startup.
 *
 * <p>This class logs through its own logger, which {@code application.yaml} pins to {@code INFO}:
 * the root level defaults to {@code WARN}, and the line would otherwise be invisible.
 */
@NullMarked
public final class ConfigSummary {

  private static final Logger LOGGER = LoggerFactory.getLogger(ConfigSummary.class);

  private final String title;
  private final List<String> entries = new ArrayList<>();

  private ConfigSummary(final String title) {
    this.title = title;
  }

  public static ConfigSummary of(final String title) {
    return new ConfigSummary(title);
  }

  /** Adds {@code key=value}. A null value is printed as {@code null}. */
  public ConfigSummary add(final String key, final @Nullable Object value) {
    entries.add(key + "=" + value);
    return this;
  }

  /**
   * Adds an address without user info, query and fragment, as these can carry credentials. An
   * address without a host is replaced by a placeholder, as the credentials cannot be told apart.
   */
  public ConfigSummary uri(final String key, final @Nullable URI uri) {
    return add(key, uri == null ? null : withoutCredentials(uri));
  }

  /**
   * Adds the connection and job worker settings of every named client. The authentication settings
   * are deliberately not read.
   */
  public ConfigSummary clients(final MultiCamundaClientProperties clients) {
    final var described = new ArrayList<String>();
    clients
        .getClients()
        .forEach((name, client) -> described.add(name + "{" + describeClient(client) + "}"));
    return add("clients", described.stream().collect(Collectors.joining(", ", "[", "]")));
  }

  @Override
  public String toString() {
    return title + ": " + joinedEntries();
  }

  /**
   * Logs the line returned by {@code line} at {@code INFO}. A failure to build it is logged as a
   * warning instead of being thrown.
   */
  public static void logSafely(final Supplier<String> line) {
    try {
      LOGGER.info("{}", line.get());
    } catch (final Exception e) {
      LOGGER.warn("Could not describe the effective configuration", e);
    }
  }

  private String joinedEntries() {
    return String.join(", ", entries);
  }

  private static String describeClient(final CamundaClientProperties client) {
    final var defaults =
        Optional.ofNullable(client.getWorker()).map(worker -> worker.getDefaults());
    return new ConfigSummary("")
        .add("preferRestOverGrpc", client.getPreferRestOverGrpc())
        .uri("grpcAddress", client.getGrpcAddress())
        .uri("restAddress", client.getRestAddress())
        .add("maxHttpConnections", client.getMaxHttpConnections())
        .add("executionThreads", client.getExecutionThreads())
        .add(
            "maxJobsActive",
            defaults.map(CamundaClientJobWorkerProperties::getMaxJobsActive).orElse(null))
        .add(
            "pollInterval",
            defaults.map(CamundaClientJobWorkerProperties::getPollInterval).orElse(null))
        .add(
            "streamEnabled",
            defaults.map(CamundaClientJobWorkerProperties::getStreamEnabled).orElse(null))
        .joinedEntries();
  }

  private static String withoutCredentials(final URI uri) {
    final var scheme = uri.getScheme();
    final var host = uri.getHost();
    if (scheme == null || host == null) {
      return "<address without host>";
    }
    final var port = uri.getPort() == -1 ? "" : ":" + uri.getPort();
    return scheme + "://" + host + port + uri.getPath();
  }
}
