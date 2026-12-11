/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.connect.transport;

/** Hands out the transport that a forwarding transport sends each request to. */
public interface TransportLeases<T> extends AutoCloseable {

  /** Leases the current transport, which isn't closed until the lease is. */
  Lease<T> acquire();

  /** Closes the transports, once the client that uses them has closed its own transport. */
  @Override
  void close();

  /** Keeps a transport from being closed while a request is sent through it. */
  interface Lease<T> extends AutoCloseable {

    T transport();

    @Override
    void close();
  }
}
