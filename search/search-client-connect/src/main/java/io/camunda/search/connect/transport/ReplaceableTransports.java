/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.connect.transport;

import io.camunda.search.connect.configuration.ConnectConfiguration;
import java.io.Closeable;
import java.util.function.Function;

/**
 * Lets the transports of a {@link ConnectConfiguration} be replaced while they run, such as when
 * their credentials change. When a configuration has one, the connectors build each client of it
 * over a transport that forwards every request to the transport that this hands out.
 */
public interface ReplaceableTransports {

  /**
   * @param credentials the credentials in the configuration
   * @param factory builds a transport with the given credentials, and the rest of the configuration
   */
  <T extends Closeable> TransportLeases<T> leases(
      Credentials credentials, Function<Credentials, T> factory);
}
