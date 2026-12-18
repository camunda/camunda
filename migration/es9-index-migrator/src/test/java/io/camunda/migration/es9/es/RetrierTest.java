/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.transport.TransportException;
import co.elastic.clients.transport.http.TransportHttpClient;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.lang.reflect.Proxy;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class RetrierTest {

  private final Retrier retry = new Retrier(fastConfiguration());

  private static RetryConfiguration fastConfiguration() {
    final var configuration = new RetryConfiguration();
    configuration.setMaxRetries(3);
    configuration.setMinRetryDelay(Duration.ofMillis(1));
    configuration.setMaxRetryDelay(Duration.ofMillis(5));
    return configuration;
  }

  private static ElasticsearchException failure(final int status) {
    final var response =
        ErrorResponse.of(r -> r.status(status).error(e -> e.type("some_exception").reason("x")));
    return new ElasticsearchException("endpoint", response);
  }

  private static TransportException gatewayFailure(final int status) {
    final var response =
        (TransportHttpClient.Response)
            Proxy.newProxyInstance(
                RetrierTest.class.getClassLoader(),
                new Class<?>[] {TransportHttpClient.Response.class},
                (proxy, method, args) -> "statusCode".equals(method.getName()) ? status : null);
    return new TransportException(response, "gateway", "endpoint");
  }

  @Test
  void shouldBeANonRetryableClientErrorWhenNoRetryCanChangeIt() {
    assertThat(Retrier.isNonRetryableClientError(failure(403))).isTrue();
    assertThat(Retrier.isNonRetryableClientError(failure(400))).isTrue();
  }

  @Test
  void shouldBeANonRetryableClientErrorWhenAGatewayAnswersWithoutAnErrorBody() {
    assertThat(Retrier.isNonRetryableClientError(gatewayFailure(403))).isTrue();
    assertThat(Retrier.isNonRetryableClientError(gatewayFailure(429))).isFalse();
    assertThat(Retrier.isNonRetryableClientError(gatewayFailure(502))).isFalse();
  }

  @Test
  void shouldNotBeANonRetryableClientErrorOnTooManyRequestsAnOverloadOrAnUnexpectedError() {
    assertThat(Retrier.isNonRetryableClientError(failure(429))).isFalse();
    assertThat(Retrier.isNonRetryableClientError(failure(503))).isFalse();
    assertThat(Retrier.isNonRetryableClientError(failure(500))).isFalse();
    assertThat(Retrier.isNonRetryableClientError(new IOException("broken"))).isFalse();
  }

  @Test
  void shouldRetryAnIoFailureUntilItSucceeds() throws IOException {
    // given
    final var calls = new AtomicInteger();

    // when
    final var result =
        retry.call(
            "read",
            () -> {
              if (calls.incrementAndGet() < 3) {
                throw new IOException("connection reset");
              }
              return "done";
            });

    // then
    assertThat(result).isEqualTo("done");
    assertThat(calls).hasValue(3);
  }

  @ParameterizedTest
  @ValueSource(ints = {429, 502, 503, 504})
  void shouldRetryAnOverloadedOrUnavailableCluster(final int status) throws IOException {
    // given
    final var calls = new AtomicInteger();

    // when
    final var result =
        retry.call(
            "read",
            () -> {
              if (calls.incrementAndGet() < 2) {
                throw failure(status);
              }
              return status;
            });

    // then
    assertThat(result).isEqualTo(status);
    assertThat(calls).hasValue(2);
  }

  @ParameterizedTest
  @ValueSource(ints = {429, 503})
  void shouldRetryARequestThatElasticsearchRejected(final int status) throws IOException {
    // given
    final var calls = new AtomicInteger();

    // when
    final var result =
        retry.callNonIdempotent(
            "start",
            () -> {
              if (calls.incrementAndGet() < 2) {
                throw failure(status);
              }
              return status;
            });

    // then
    assertThat(result).isEqualTo(status);
    assertThat(calls).hasValue(2);
  }

  @ParameterizedTest
  @ValueSource(ints = {502, 504})
  void shouldNotRetryARequestThatMayHaveBeenApplied(final int status) {
    // given
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.callNonIdempotent(
                    "start",
                    () -> {
                      calls.incrementAndGet();
                      throw failure(status);
                    }))
        .isInstanceOf(ElasticsearchException.class);
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldNotRetryABrokenConnectionOfARequestThatMustNotRunTwice() {
    // given
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.callNonIdempotent(
                    "start",
                    () -> {
                      calls.incrementAndGet();
                      throw new IOException("connection reset");
                    }))
        .isInstanceOf(IOException.class);
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldRetryAGatewayAnswerWithoutAnEsErrorBody() throws IOException {
    // given
    final var calls = new AtomicInteger();

    // when
    final var result =
        retry.call(
            "read",
            () -> {
              if (calls.incrementAndGet() < 2) {
                throw gatewayFailure(503);
              }
              return "done";
            });

    // then
    assertThat(result).isEqualTo("done");
    assertThat(calls).hasValue(2);
  }

  @ParameterizedTest
  @ValueSource(ints = {400, 404, 500})
  void shouldNotRetryARejectedRequest(final int status) {
    // given
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.call(
                    "read",
                    () -> {
                      calls.incrementAndGet();
                      throw failure(status);
                    }))
        .isInstanceOf(ElasticsearchException.class);
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldNotRetryARejectedGatewayAnswer() {
    // given
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.call(
                    "read",
                    () -> {
                      calls.incrementAndGet();
                      throw gatewayFailure(404);
                    }))
        .isInstanceOf(TransportException.class);
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldRetryASocketTimeout() throws IOException {
    // given: a timeout is an InterruptedIOException, which is otherwise not retried
    final var calls = new AtomicInteger();

    // when
    final var result =
        retry.call(
            "read",
            () -> {
              if (calls.incrementAndGet() < 2) {
                throw new SocketTimeoutException("read timed out");
              }
              return "done";
            });

    // then
    assertThat(result).isEqualTo("done");
    assertThat(calls).hasValue(2);
  }

  @Test
  void shouldRetryAConnectionFailureWrappedByTheLowLevelClient() throws IOException {
    // given: a refused connection can pass once Elasticsearch is back, wrapped or not
    final var calls = new AtomicInteger();

    // when
    final var result =
        retry.call(
            "read",
            () -> {
              if (calls.incrementAndGet() < 2) {
                throw new IOException("es: Connection refused", new ConnectException("refused"));
              }
              return "done";
            });

    // then
    assertThat(result).isEqualTo("done");
    assertThat(calls).hasValue(2);
  }

  @Test
  void shouldNotRetryAnInterruption() {
    // given
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.call(
                    "read",
                    () -> {
                      calls.incrementAndGet();
                      throw new InterruptedIOException("interrupted");
                    }))
        .isInstanceOf(InterruptedIOException.class);
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldNotRetryAFailureThatCannotPass() {
    // given
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.call(
                    "read",
                    () -> {
                      calls.incrementAndGet();
                      throw new UnknownHostException("es");
                    }))
        .isInstanceOf(UnknownHostException.class);
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldNotRetryAnUnknownHostWrappedByTheLowLevelClient() {
    // given: the rest5 client rethrows the cause inside a plain IOException
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.call(
                    "read",
                    () -> {
                      calls.incrementAndGet();
                      throw new IOException(
                          "es: Name or service not known", new UnknownHostException("es"));
                    }))
        .isInstanceOf(IOException.class);
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldNotRetryASslFailureWrappedByTheLowLevelClient() {
    // given
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.call(
                    "read",
                    () -> {
                      calls.incrementAndGet();
                      throw new IOException(
                          "Unrecognized SSL message, plaintext connection?",
                          new SSLException("Unrecognized SSL message, plaintext connection?"));
                    }))
        .isInstanceOf(IOException.class);
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldNotRetryAnUnexpectedError() {
    // given
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.call(
                    "read",
                    () -> {
                      calls.incrementAndGet();
                      throw new IllegalStateException("bug");
                    }))
        .isInstanceOf(IllegalStateException.class);
    assertThat(calls).hasValue(1);
  }

  @Test
  void shouldGiveUpAfterTheConfiguredAttempts() {
    // given
    final var calls = new AtomicInteger();

    // when / then
    assertThatThrownBy(
            () ->
                retry.call(
                    "read",
                    () -> {
                      calls.incrementAndGet();
                      throw new IOException("down");
                    }))
        .isInstanceOf(IOException.class);
    assertThat(calls).hasValue(3);
  }
}
