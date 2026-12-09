/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest5_client.low_level.ResponseException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

final class IndexOperationsTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String HEALTH =
      """
      {"cluster_name":"c","status":"%s","timed_out":%s,"number_of_nodes":1,
       "number_of_data_nodes":1,"active_primary_shards":1,"active_shards":1,
       "relocating_shards":0,"initializing_shards":0,"unassigned_shards":0,"unassigned_primary_shards":0,
       "delayed_unassigned_shards":0,"number_of_pending_tasks":0,"number_of_in_flight_fetch":0,
       "task_max_waiting_in_queue_millis":0,"active_shards_percent_as_number":100.0}\
      """;
  private static final String TASK =
      """
      {"completed":%s,%s"task":{"node":"n","id":1,"type":"t","action":"a",
       "start_time_in_millis":0,"running_time_in_nanos":0,"cancellable":false,"headers":{}}}\
      """;

  private final FakeElasticsearch elasticsearch = new FakeElasticsearch();

  @Test
  void shouldSendAnEmptyMetaSoThatTheMarkerIsCleared() throws IOException {
    // when
    final var body = JSON.readTree(read(IndexOperations.metaBody(Map.of())));

    // then
    assertThat(body.get("_meta").isObject()).isTrue();
    assertThat(body.get("_meta").isEmpty()).isTrue();
  }

  @Test
  void shouldSendEveryMetaEntry() throws IOException {
    // given
    final var mapper = new JacksonJsonpMapper();
    final Map<String, JsonData> meta =
        Map.of("owner", JsonData.of("zeebe", mapper), "n", JsonData.of(Map.of("a", 1), mapper));

    // when
    final JsonNode body = JSON.readTree(read(IndexOperations.metaBody(meta)));

    // then
    assertThat(body.get("_meta").get("owner").asText()).isEqualTo("zeebe");
    assertThat(body.get("_meta").get("n").get("a").asInt()).isEqualTo(1);
  }

  @Test
  void shouldKeepWaitingForGreenWhileTheWaitSlicesRunOut() throws IOException {
    // given: Elasticsearch answers a slice that ran out with timed_out=true
    elasticsearch.answer("GET /_cluster/health/idx", 200, HEALTH.formatted("yellow", true));
    elasticsearch.answer("GET /_cluster/health/idx", 200, HEALTH.formatted("yellow", true));
    elasticsearch.answer("GET /_cluster/health/idx", 200, HEALTH.formatted("green", false));

    // when
    operations(Duration.ofHours(1)).awaitGreen("idx");

    // then
    assertThat(elasticsearch.requests("GET /_cluster/health/idx")).isEqualTo(3);
  }

  @Test
  void shouldGiveUpWaitingForGreenWhenTheBudgetIsSpent() {
    // given
    elasticsearch.answer("GET /_cluster/health/idx", 200, HEALTH.formatted("yellow", true));

    // when / then
    assertThatThrownBy(() -> operations(Duration.ZERO).awaitGreen("idx"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("idx is not green");
  }

  @Test
  void shouldKeepWaitingForTheReindexWhenAWaitSliceRunsOut() throws IOException {
    // given
    elasticsearch.answer("POST /_reindex", 200, "{\"task\":\"n:1\"}");
    elasticsearch.answer("GET /_tasks/n:1", 500, error("timeout_exception"));
    elasticsearch.answer("GET /_tasks/n:1", 200, TASK.formatted(false, ""));
    elasticsearch.answer("GET /_tasks/n:1", 200, TASK.formatted(true, ""));

    // when
    operations(Duration.ofHours(1)).reindex("source", "tmp");

    // then
    assertThat(elasticsearch.requests("GET /_tasks/n:1")).isEqualTo(3);
  }

  @Test
  void shouldNotTakeAnotherErrorOfTheWaitForATimeout() {
    // given
    elasticsearch.answer("POST /_reindex", 200, "{\"task\":\"n:1\"}");
    elasticsearch.answer("GET /_tasks/n:1", 500, error("illegal_state_exception"));

    // when / then
    assertThatThrownBy(() -> operations(Duration.ofHours(1)).reindex("source", "tmp"))
        .isInstanceOf(ResponseException.class);
  }

  @Test
  void shouldFailWhenTheReindexTaskEndsWithAnError() {
    // given
    elasticsearch.answer("POST /_reindex", 200, "{\"task\":\"n:1\"}");
    final var failed =
        TASK.formatted(
            true, "\"error\":{\"type\":\"es_rejected_execution_exception\",\"reason\":\"r\"},");
    elasticsearch.answer("GET /_tasks/n:1", 200, failed);

    // when / then
    assertThatThrownBy(() -> operations(Duration.ofHours(1)).reindex("source", "tmp"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("the reindex of source failed");
  }

  @Test
  void shouldFailWhenTheReindexTaskReportsFailures() {
    // given
    elasticsearch.answer("POST /_reindex", 200, "{\"task\":\"n:1\"}");
    final var failed = TASK.formatted(true, "\"response\":{\"failures\":[{\"cause\":{}}]},");
    elasticsearch.answer("GET /_tasks/n:1", 200, failed);

    // when / then
    assertThatThrownBy(() -> operations(Duration.ofHours(1)).reindex("source", "tmp"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("the reindex of source failed");
  }

  @Test
  void shouldCompleteAReindexWithoutFailures() {
    // given
    elasticsearch.answer("POST /_reindex", 200, "{\"task\":\"n:1\"}");
    elasticsearch.answer(
        "GET /_tasks/n:1", 200, TASK.formatted(true, "\"response\":{\"failures\":[]},"));

    // when / then
    assertThatCode(() -> operations(Duration.ofHours(1)).reindex("source", "tmp"))
        .doesNotThrowAnyException();
  }

  @AfterEach
  void stopElasticsearch() {
    elasticsearch.stop();
  }

  private IndexOperations operations(final Duration greenBudget) {
    final var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .addFirst(
            new MapPropertySource(
                "test",
                Map.of(
                    "camunda.data.secondary-storage.type",
                    "elasticsearch",
                    "camunda.data.secondary-storage.elasticsearch.url",
                    elasticsearch.url())));
    return new IndexOperations(
        ElasticsearchClientFactory.create(environment), new Retrier(), "1s", greenBudget);
  }

  private static String error(final String type) {
    return """
        {"error":{"root_cause":[{"type":"%1$s","reason":"r"}],"type":"%1$s","reason":"r"},
         "status":500}\
        """
        .formatted(type);
  }

  private static String read(final StringReader reader) throws IOException {
    final var writer = new StringWriter();
    reader.transferTo(writer);
    return writer.toString();
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "{\"failures\": [{\"cause\": {}}]} | true",
        "{\"failures\": []} | false",
        "{\"total\": 1} | false"
      })
  void shouldSeeFailuresOfAReindexResponse(final String response, final boolean expected) {
    // given
    final var data = JsonData.fromJson(response);

    // when / then
    assertThat(IndexOperations.hasFailures(data)).isEqualTo(expected);
  }

  @Test
  void shouldSeeNoFailuresWithoutAReindexResponse() {
    // when / then
    assertThat(IndexOperations.hasFailures(null)).isFalse();
  }

  /** Answers each request with the next canned response for its method and path. */
  private static final class FakeElasticsearch {
    private final Map<String, Deque<Response>> answers = new HashMap<>();
    private final Map<String, Integer> counts = new HashMap<>();
    private final HttpServer server;

    FakeElasticsearch() {
      try {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
      } catch (final IOException e) {
        throw new IllegalStateException(e);
      }
      server.createContext(
          "/",
          exchange -> {
            final var key = exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath();
            final Response response;
            synchronized (this) {
              counts.merge(key, 1, Integer::sum);
              final var queue = answers.getOrDefault(key, new ArrayDeque<>());
              // the last answer repeats
              response = queue.size() > 1 ? queue.poll() : queue.peek();
            }
            final var status = response == null ? 404 : response.status();
            final var body =
                (response == null ? "{}" : response.body()).getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.getResponseHeaders().add("X-Elastic-Product", "Elasticsearch");
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
          });
      server.start();
    }

    synchronized void answer(final String request, final int status, final String body) {
      answers.computeIfAbsent(request, k -> new ArrayDeque<>()).add(new Response(status, body));
    }

    synchronized int requests(final String request) {
      return counts.getOrDefault(request, 0);
    }

    String url() {
      return "http://localhost:" + server.getAddress().getPort();
    }

    void stop() {
      server.stop(0);
    }

    private record Response(int status, String body) {}
  }
}
