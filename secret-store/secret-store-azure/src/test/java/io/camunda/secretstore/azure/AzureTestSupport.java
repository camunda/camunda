/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.List;
import java.util.UUID;

/** What the Azure integration tests share about their host and test data. */
final class AzureTestSupport {

  /**
   * Where MSAL looks for a managed identity endpoint. It reads them from the process environment,
   * not the store's, so on a host that sets one it would skip the test's IMDS.
   */
  static final List<String> MANAGED_IDENTITY_SOURCES =
      List.of(
          "IDENTITY_ENDPOINT",
          "IDENTITY_HEADER",
          "MSI_ENDPOINT",
          "IMDS_ENDPOINT",
          "AZURE_POD_IDENTITY_AUTHORITY_HOST");

  private AzureTestSupport() {}

  /**
   * Skips the tests on a host that sets one of {@link #MANAGED_IDENTITY_SOURCES}, or fails them in
   * CI, where a skipped suite would go unnoticed.
   *
   * @param imds what the tests serve managed identity tokens from, for the message
   */
  static void assumeNoManagedIdentitySource(final String imds) {
    final var noSourceSet =
        MANAGED_IDENTITY_SOURCES.stream().allMatch(variable -> System.getenv(variable) == null);
    final var message =
        "MSAL would get managed identity tokens from this host, not "
            + imds
            + ": one of "
            + MANAGED_IDENTITY_SOURCES
            + " is set";
    if (System.getenv("CI") != null) {
      assertThat(noSourceSet).as(message).isTrue();
    }
    assumeTrue(noSourceSet, message);
  }

  static String shortId() {
    return UUID.randomUUID().toString().substring(0, 8);
  }
}
