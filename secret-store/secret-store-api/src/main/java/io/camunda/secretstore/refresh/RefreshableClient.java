/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.refresh;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;

/**
 * A client built from configuration values, such as a database connection pool, that can take new
 * values while it runs. See {@link SwappableClient} for the usual way to implement it.
 */
public interface RefreshableClient {

  /** The name of the client in logs, such as {@code elasticsearch}. */
  String name();

  /**
   * The configuration properties the client is built from that can refer to a secret, without the
   * {@code camunda.} prefix, such as {@code data.secondary-storage.elasticsearch.password}.
   */
  Set<String> properties();

  /**
   * The files the client reads, such as a trust store. The client is refreshed when their content
   * changes.
   */
  default Set<Path> files() {
    return Set.of();
  }

  /**
   * Builds a new client from the given values, and the rest of the configuration the current client
   * was built from, and switches to it. If this fails, the current client stays in use. It's called
   * by one thread at a time.
   *
   * @param values the current value of each property in {@link #properties()} that refers to a
   *     secret
   * @throws ClientRefreshException if the client kept its current values, for example because the
   *     new client couldn't be built or failed its check, with the {@link
   *     ClientRefreshException#outcome() outcome} of the check where it can tell
   */
  void refresh(Map<String, String> values);
}
