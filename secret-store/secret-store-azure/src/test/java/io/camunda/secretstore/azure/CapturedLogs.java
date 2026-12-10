/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.test.util.logging.LogCapturer;
import java.util.List;
import org.apache.logging.log4j.Level;

/** The DEBUG logs of the Azure SDK, MSAL and the secret stores, captured together. */
record CapturedLogs(List<LogCapturer> capturers) implements AutoCloseable {

  private static final List<String> SDK_AND_STORE_LOGGERS =
      List.of("com.azure", "com.microsoft.aad", "io.camunda.secretstore");

  static CapturedLogs sdkAndStore() {
    return new CapturedLogs(
        SDK_AND_STORE_LOGGERS.stream()
            .map(logger -> LogCapturer.capturing(logger, Level.DEBUG))
            .toList());
  }

  /** Asserts that no message or logged exception contains any of {@code secrets}. */
  void assertNoneContain(final List<String> secrets) {
    // each logger must have logged something, or this would pass for a logger never captured
    assertThat(capturers).allSatisfy(log -> assertThat(log.messages()).isNotEmpty());
    assertThat(secrets)
        .allSatisfy(
            secret ->
                assertThat(capturers)
                    .as("logs or logged exceptions containing a secret")
                    .noneMatch(log -> log.containsInMessagesOrThrowables(secret)));
  }

  @Override
  public void close() {
    capturers.forEach(LogCapturer::close);
  }
}
