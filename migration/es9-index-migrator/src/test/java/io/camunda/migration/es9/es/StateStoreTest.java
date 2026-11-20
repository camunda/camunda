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
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.sun.net.httpserver.HttpServer;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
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
  void shouldRetryAReadThatFailsTransiently() throws Exception {
    // given an ES that is unavailable
    final var requests = new AtomicInteger();
    final var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/",
        exchange -> {
          requests.incrementAndGet();
          final var body =
              "{\"error\":{\"type\":\"unavailable\",\"reason\":\"x\"},\"status\":503}".getBytes();
          exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
          exchange.getResponseHeaders().add("Content-Type", "application/json");
          exchange.sendResponseHeaders(503, body.length);
          exchange.getResponseBody().write(body);
          exchange.close();
        });
    server.start();
    final var configuration = new RetryConfiguration();
    configuration.setMaxRetries(3);
    configuration.setMinRetryDelay(Duration.ofMillis(1));
    configuration.setMaxRetryDelay(Duration.ofMillis(5));
    try (final var low =
        Rest5Client.builder(new HttpHost("http", "127.0.0.1", server.getAddress().getPort()))
            .build()) {
      final var client =
          new ElasticsearchClient(new Rest5ClientTransport(low, new JacksonJsonpMapper()));
      final var store = new StateStore(client, new EsRetry(configuration));

      // when / then
      assertThatThrownBy(store::read).isInstanceOf(IOException.class);
      assertThat(requests).hasValue(3);
    } finally {
      server.stop(0);
    }
  }
}
