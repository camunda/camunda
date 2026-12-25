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
 * Enables transport replacement without rebuilding clients bound to a {@link ConnectConfiguration}.
 */
public interface ReplaceableTransports {

  /**
   * @param credentials initial credentials
   * @param factory builds a transport with new credentials and otherwise unchanged settings
   */
  <T extends Closeable> TransportLeases<T> leases(
      Credentials credentials, Function<Credentials, T> factory);
}
