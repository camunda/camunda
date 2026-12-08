/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.nimbusds.jose.jwk.source.JWKSetRetrievalException;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.net.SocketTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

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

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "Server returned HTTP response code: 403 for URL: http://u:s3cret@idp.test/certs"
            + " | JWKSetRetrievalException <- IOException: HTTP 403",
        "Server returned HTTP response code: 500 for URL: http://idp.test/certs?t=s3cret"
            + " | JWKSetRetrievalException <- IOException: HTTP 500",
        "HTTP 302: s3cret         | JWKSetRetrievalException <- IOException: HTTP 302",
        "HTTP 304: null           | JWKSetRetrievalException <- IOException: HTTP 304",
        "Connection reset s3cret  | JWKSetRetrievalException <- IOException",
        "see HTTP 404: s3cret     | JWKSetRetrievalException <- IOException"
      })
  void shouldNameOnlyTheStatusCodeOfAnHttpError(final String message, final String expected) {
    // given
    final var failure =
        new JWKSetRetrievalException(
            "Couldn't retrieve JWK set from URL: " + message, new IOException(message));

    // when
    final var description = FailureDescription.describe(failure);

    // then
    assertThat(description).isEqualTo(expected);
  }

  @Test
  void shouldNotNameAStatusCodeFromASubclassOfIOException() {
    // when
    final var description =
        FailureDescription.describe(
            new FileNotFoundException("Server returned HTTP response code: 404 for URL: s3cret"));

    // then
    assertThat(description).isEqualTo("FileNotFoundException");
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
