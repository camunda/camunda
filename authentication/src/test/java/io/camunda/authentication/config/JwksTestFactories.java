/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

/** Opens the package-private timings of {@link JWSKeySelectorFactory} to tests elsewhere. */
public final class JwksTestFactories {

  private JwksTestFactories() {}

  /** A factory with the default timings, except for the given refresh and read timeouts. */
  public static JWSKeySelectorFactory withRefreshAndReadTimeout(
      final long refreshTimeout, final int readTimeout) {
    final var defaults = JWSKeySelectorFactory.Timings.DEFAULT;
    return new JWSKeySelectorFactory(
        new JWSKeySelectorFactory.Timings(
            defaults.connectTimeout(),
            readTimeout,
            defaults.timeToLive(),
            refreshTimeout,
            defaults.refreshAhead()));
  }
}
