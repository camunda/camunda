/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.SocketTimeoutException;
import org.junit.jupiter.api.Test;

final class FailureDescriptionTest {

  @Test
  void shouldNameTheExceptionChainOutermostFirstWithoutAnyMessage() {
    // given
    final var failure =
        new IllegalStateException(
            "failed for http://user:s3cret@idp.example.com/certs",
            new IOException("Read timed out", new SocketTimeoutException("s3cret")));

    // when
    final var description = FailureDescription.describe(failure);

    // then
    assertThat(description)
        .isEqualTo("IllegalStateException <- IOException <- SocketTimeoutException");
  }

  @Test
  void shouldStopAtAFixedDepth() {
    // given
    var chain = new RuntimeException("root");
    for (var i = 0; i < 10; i++) {
      chain = new RuntimeException("level " + i, chain);
    }

    // when
    final var description = FailureDescription.describe(chain);

    // then
    assertThat(description.split(" <- ")).hasSize(4);
  }

  @Test
  void shouldNameASelfCausedFailureOnce() {
    // when
    final var description = FailureDescription.describe(new SelfCausedException());

    // then
    assertThat(description).isEqualTo("SelfCausedException");
  }

  private static final class SelfCausedException extends RuntimeException {
    @Override
    public synchronized Throwable getCause() {
      return this;
    }
  }
}
