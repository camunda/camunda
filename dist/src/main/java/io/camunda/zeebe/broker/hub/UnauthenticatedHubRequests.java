/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.hub;

import io.camunda.fanout.client.port.RequestAuthenticator;
import java.util.function.BiConsumer;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Sends the requests to Hub without credentials. A stand-in until the Camunda security library
 * provides the request authenticator; Hub refuses these requests outside of tests.
 */
@NullMarked
final class UnauthenticatedHubRequests implements RequestAuthenticator {

  private static final Logger LOG = LoggerFactory.getLogger(UnauthenticatedHubRequests.class);

  UnauthenticatedHubRequests() {
    LOG.warn(
        "Hub requests are sent without credentials, as no request authenticator is configured");
  }

  @Override
  public void applyCredentials(final BiConsumer<String, String> header) {
    // no credentials to apply
  }

  @Override
  public boolean shouldRetryRequest(final int statusCode) {
    // without credentials, a refused request is refused again
    return false;
  }
}
