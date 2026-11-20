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

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.ResponseException;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.sun.net.httpserver.HttpServer;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntUnaryOperator;
import org.apache.hc.core5.http.HttpHost;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

final class StateStoreTest {

  @Test
  void shouldReadTheJobUidFromTheEnvironmentVariable() {
    // given
    final var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(new MapPropertySource("test", Map.of("ES9_MIGRATION_JOB_UID", "uid-1")));

    // when / then
    assertThat(StateStore.jobUid(environment)).isEqualTo("uid-1");
  }

  @Test
  void shouldFailWhenTheJobUidIsBlank() {
    // given
    final var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(new MapPropertySource("test", Map.of("ES9_MIGRATION_JOB_UID", "  ")));

    // when / then
    assertThatThrownBy(() -> StateStore.jobUid(environment))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ES9_MIGRATION_JOB_UID");
  }

  @Test
  void shouldFailWhenTheJobUidIsMissing() {
    // given
    final var environment = new StandardEnvironment();
    // a real shell variable of the same name must not leak into the test
    environment
        .getPropertySources()
        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);

    // when / then
    assertThatThrownBy(() -> StateStore.jobUid(environment))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("ES9_MIGRATION_JOB_UID");
  }

  @Test
  void shouldGiveUpAfterRetryingAReadThatKeepsFailing() throws Exception {
    // given an ES that stays unavailable
    final var requests = new AtomicInteger();

    // when / then
    try (final var es = StubEs.respondingWith(requests, count -> 503)) {
      assertThatThrownBy(es.store()::read).isInstanceOf(ResponseException.class);
    }
    assertThat(requests).hasValue(3);
  }

  @Test
  void shouldNotRetryAReadThatFailsForGood() throws Exception {
    // given an ES that fails with a status that does not pass
    final var requests = new AtomicInteger();

    // when / then
    try (final var es = StubEs.respondingWith(requests, count -> 500)) {
      assertThatThrownBy(es.store()::read).isInstanceOf(IOException.class);
    }
    assertThat(requests).hasValue(1);
  }

  @Test
  void shouldReadAfterATransientFailure() throws Exception {
    // given an ES that is unavailable once
    final var requests = new AtomicInteger();

    // when
    try (final var es = StubEs.respondingWith(requests, count -> count == 1 ? 503 : 200)) {
      // then the document is reported missing, as the second answer says
      assertThat(es.store().read()).isEmpty();
    }
    assertThat(requests).hasValue(2);
  }

  /** An ES stand-in that answers every request with the status the test chooses. */
  private static final class StubEs implements AutoCloseable {

    private final HttpServer server;
    private final Rest5Client low;
    private final StateStore store;

    private StubEs(final HttpServer server, final Rest5Client low, final StateStore store) {
      this.server = server;
      this.low = low;
      this.store = store;
    }

    static StubEs respondingWith(
        final AtomicInteger requests, final IntUnaryOperator statusOfRequest) throws IOException {
      final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext(
          "/",
          exchange -> {
            final var status = statusOfRequest.applyAsInt(requests.incrementAndGet());
            final var body =
                (status == 200
                        ? "{\"_index\":\"es9-migration-state\",\"_id\":\"state\",\"found\":false}"
                        : "{\"error\":{\"type\":\"failure\",\"reason\":\"x\"},\"status\":"
                            + status
                            + "}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
          });
      server.start();
      final var configuration = new RetryConfiguration();
      configuration.setMaxRetries(3);
      configuration.setMinRetryDelay(Duration.ofMillis(1));
      configuration.setMaxRetryDelay(Duration.ofMillis(5));
      final var low =
          Rest5Client.builder(new HttpHost("http", "127.0.0.1", server.getAddress().getPort()))
              .build();
      final var client =
          new ElasticsearchClient(new Rest5ClientTransport(low, new JacksonJsonpMapper()));
      return new StubEs(server, low, new StateStore(client, new EsRetry(configuration)));
    }

    StateStore store() {
      return store;
    }

    @Override
    public void close() throws IOException {
      low.close();
      server.stop(0);
    }
  }
}
