/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.connect.transport;

/** Tracks in-flight requests across transport replacements. */
public interface TransportLeases<T> extends AutoCloseable {

  /** Callers must release the lease when the request completes. */
  Lease<T> acquire();

  @Override
  void close();

  interface Lease<T> extends AutoCloseable {

    T transport();

    @Override
    void close();
  }
}
