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

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest5_client.low_level.ResponseException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import io.camunda.migration.es9.MigratorSettings;
import io.camunda.zeebe.util.retry.RetryConfiguration;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

final class IndexOperationsTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final IndexOperations.Precondition NO_PRECONDITION = () -> {};
  private static final String HEALTH =
      """
      {"cluster_name":"c","status":"%s","timed_out":%s,"number_of_nodes":1,
       "number_of_data_nodes":1,"active_primary_shards":1,"active_shards":1,
       "relocating_shards":0,"initializing_shards":0,"unassigned_shards":0,"unassigned_primary_shards":0,
       "delayed_unassigned_shards":0,"number_of_pending_tasks":0,"number_of_in_flight_fetch":0,
       "task_max_waiting_in_queue_millis":0,"active_shards_percent_as_number":100.0}\
      """;
  private static final String REFRESH =
      "{\"_shards\":{\"total\":2,\"successful\":%d,\"failed\":%d}}";
  private static final String TASK =
      """
      {"completed":%s,%s"task":{"node":"n","id":1,"type":"t","action":"a",
       "start_time_in_millis":0,"running_time_in_nanos":0,"cancellable":false,"headers":{}}}\
      """;

  private final FakeElasticsearch elasticsearch = new FakeElasticsearch();
  private final List<ElasticsearchClient> clients = new ArrayList<>();

  @AfterEach
  void stopElasticsearch() throws IOException {
    for (final var client : clients) {
      client._transport().close();
    }
    elasticsearch.stop();
  }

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
    operations().awaitGreen("idx");

    // then
    assertThat(elasticsearch.requests("GET /_cluster/health/idx")).isEqualTo(3);
  }

  @Test
  void shouldGiveUpWaitingForGreenWhenTheBudgetIsSpent() {
    // given
    elasticsearch.answer("GET /_cluster/health/idx", 200, HEALTH.formatted("yellow", true));

    // when / then: the clock runs half the budget further with every reading
    final var clock = new SteppingClock(Duration.ofMinutes(30));
    assertThatThrownBy(() -> operations(clock).awaitGreen("idx"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("idx is not green after PT1H");
    assertThat(elasticsearch.requests("GET /_cluster/health/idx")).isEqualTo(3);
  }

  @Test
  void shouldKeepWaitingForTheReindexWhenAWaitSliceRunsOut() throws IOException {
    // given
    elasticsearch.answer("POST /_reindex", 200, "{\"task\":\"n:1\"}");
    elasticsearch.answer("GET /_tasks/n:1", 500, error("timeout_exception"));
    elasticsearch.answer("GET /_tasks/n:1", 200, TASK.formatted(false, ""));
    elasticsearch.answer("GET /_tasks/n:1", 200, TASK.formatted(true, ""));

    // when
    operations().reindex("source", "tmp", NO_PRECONDITION);

    // then
    assertThat(elasticsearch.requests("GET /_tasks/n:1")).isEqualTo(3);
  }

  @Test
  void shouldNotTakeAnotherErrorOfTheWaitForATimeout() {
    // given
    elasticsearch.answer("POST /_reindex", 200, "{\"task\":\"n:1\"}");
    elasticsearch.answer("GET /_tasks/n:1", 500, error("illegal_state_exception"));

    // when / then
    assertThatThrownBy(() -> operations().reindex("source", "tmp", NO_PRECONDITION))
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
    assertThatThrownBy(() -> operations().reindex("source", "tmp", NO_PRECONDITION))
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
    assertThatThrownBy(() -> operations().reindex("source", "tmp", NO_PRECONDITION))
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
    assertThatCode(() -> operations().reindex("source", "tmp", NO_PRECONDITION))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldStartTheReindexAgainWhenElasticsearchRejectedTheFirstRequest() {
    // given
    elasticsearch.answer("POST /_reindex", 503, error("unavailable_shards_exception"));
    elasticsearch.answer("POST /_reindex", 200, "{\"task\":\"n:1\"}");
    elasticsearch.answer(
        "GET /_tasks/n:1", 200, TASK.formatted(true, "\"response\":{\"failures\":[]},"));

    // when / then
    assertThatCode(() -> operations(fastRetries()).reindex("source", "tmp", NO_PRECONDITION))
        .doesNotThrowAnyException();
    assertThat(elasticsearch.requests("POST /_reindex")).isEqualTo(2);
  }

  @Test
  void shouldNotStartTheReindexAgainWhenTheFirstRequestMayHaveRun() {
    // given
    elasticsearch.answer("POST /_reindex", 504, error("gateway_timeout_exception"));

    // when / then
    assertThatThrownBy(() -> operations(fastRetries()).reindex("source", "tmp", NO_PRECONDITION))
        .isInstanceOf(IOException.class);
    assertThat(elasticsearch.requests("POST /_reindex")).isEqualTo(1);
  }

  @Test
  void shouldNotStartTheReindexOnARetryAfterATakeover() {
    // given: the first request is rejected, and the pod is superseded while it backs off
    elasticsearch.answer("POST /_reindex", 503, error("unavailable_shards_exception"));
    final var takenOverOnTheSecondAttempt = takenOverOnTheSecondAttempt();

    // when / then
    assertThatThrownBy(
            () -> operations(fastRetries()).reindex("source", "tmp", takenOverOnTheSecondAttempt))
        .hasMessageContaining("superseded");
    assertThat(elasticsearch.requests("POST /_reindex")).isEqualTo(1);
  }

  @Test
  void shouldNotCreateTheIndexOnARetryAfterATakeover() {
    // given: the first request is rejected, and the pod is superseded while it backs off
    elasticsearch.answer("PUT /tmp", 503, error("unavailable_shards_exception"));
    final var takenOverOnTheSecondAttempt = takenOverOnTheSecondAttempt();

    // when / then
    assertThatThrownBy(
            () ->
                operations(fastRetries())
                    .create("tmp", "{}", TypeMapping.of(m -> m), takenOverOnTheSecondAttempt))
        .hasMessageContaining("superseded");
    assertThat(elasticsearch.requests("PUT /tmp")).isEqualTo(1);
  }

  @Test
  void shouldNotWriteTheMarkerOnARetryAfterATakeover() {
    // given: the first write is rejected, and the pod is superseded while it backs off
    elasticsearch.answer("PUT /idx/_mapping", 503, error("unavailable_shards_exception"));
    final var takenOverOnTheSecondAttempt = takenOverOnTheSecondAttempt();

    // when / then
    assertThatThrownBy(
            () -> operations(fastRetries()).writeMeta("idx", Map.of(), takenOverOnTheSecondAttempt))
        .hasMessageContaining("superseded");
    assertThat(elasticsearch.requests("PUT /idx/_mapping")).isEqualTo(1);
  }

  @Test
  void shouldNotWriteASettingOnARetryAfterATakeover() {
    // given: the first write is rejected, and the pod is superseded while it backs off
    elasticsearch.answer("PUT /idx/_settings", 503, error("unavailable_shards_exception"));
    final var takenOverOnTheSecondAttempt = takenOverOnTheSecondAttempt();

    // when / then
    assertThatThrownBy(
            () ->
                operations(fastRetries())
                    .putSetting("idx", "index.blocks.write", "true", takenOverOnTheSecondAttempt))
        .hasMessageContaining("superseded");
    assertThat(elasticsearch.requests("PUT /idx/_settings")).isEqualTo(1);
  }

  @Test
  void shouldRetryASettingThatWasAnsweredWithATransientError() throws IOException {
    // given
    elasticsearch.answer("PUT /idx/_settings", 503, error("unavailable_shards_exception"));
    elasticsearch.answer("PUT /idx/_settings", 200, "{\"acknowledged\":true}");

    // when
    operations(fastRetries()).putSetting("idx", "index.blocks.write", "true", NO_PRECONDITION);

    // then
    assertThat(elasticsearch.requests("PUT /idx/_settings")).isEqualTo(2);
  }

  @Test
  void shouldRetryARefreshThatFailedOnAShard() throws IOException {
    // given
    elasticsearch.answer("POST /idx/_refresh", 200, REFRESH.formatted(1, 1));
    elasticsearch.answer("POST /idx/_refresh", 200, REFRESH.formatted(2, 0));

    // when
    operations(fastRetries()).refresh("idx");

    // then
    assertThat(elasticsearch.requests("POST /idx/_refresh")).isEqualTo(2);
  }

  @Test
  void shouldNotTakeAnIncompleteTaskListingForNoRunningReindex() {
    // given: a node did not answer, so its task may be missing from the listing
    elasticsearch.answer(
        "GET /_tasks",
        200,
        "{\"node_failures\":[{\"type\":\"failed_node_exception\",\"reason\":\"gone\","
            + "\"node_id\":\"n2\"}],\"nodes\":{}}");

    // when / then
    assertThatThrownBy(() -> operations(fastRetries()).findReindexTask("source"))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("incomplete")
        .hasMessageContaining("node failures: [")
        .hasMessageContaining("task failures: [");
    assertThat(elasticsearch.requests("GET /_tasks")).isGreaterThan(1);
  }

  @Test
  void shouldFailWhenARefreshKeepsFailingOnAShard() {
    // given
    elasticsearch.answer("POST /idx/_refresh", 200, REFRESH.formatted(1, 1));

    // when / then
    assertThatThrownBy(() -> operations(fastRetries()).refresh("idx"))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("the refresh of idx failed on 1 shards");
    assertThat(elasticsearch.requests("POST /idx/_refresh")).isGreaterThan(1);
  }

  @Test
  void shouldAcceptARefreshThatSucceededOnEveryShard() {
    // given
    elasticsearch.answer("POST /idx/_refresh", 200, REFRESH.formatted(2, 0));

    // when / then
    assertThatCode(() -> operations().refresh("idx")).doesNotThrowAnyException();
  }

  private static Retrier fastRetries() {
    final var configuration = new RetryConfiguration();
    configuration.setMaxRetries(3);
    configuration.setMinRetryDelay(Duration.ofMillis(1));
    configuration.setMaxRetryDelay(Duration.ofMillis(5));
    return new Retrier(configuration);
  }

  private IndexOperations operations() {
    return operations(new Retrier());
  }

  private IndexOperations operations(final Retrier retrier) {
    return operations(retrier, Clock.systemUTC());
  }

  /** A pod that is superseded while it backs off: the first attempt passes, the second does not. */
  private static IndexOperations.Precondition takenOverOnTheSecondAttempt() {
    final var attempts = new AtomicInteger();
    return () -> {
      if (attempts.incrementAndGet() == 2) {
        throw new IllegalStateException("superseded");
      }
    };
  }

  private IndexOperations operations(final Clock clock) {
    return operations(new Retrier(), clock);
  }

  private IndexOperations operations(final Retrier retrier, final Clock clock) {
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
                    elasticsearch.url(),
                    MigratorSettings.WAIT_SLICE_VARIABLE,
                    "1s",
                    MigratorSettings.GREEN_TIMEOUT_VARIABLE,
                    "1h")));
    final var client = ElasticsearchClientFactory.create(environment);
    clients.add(client);
    return new IndexOperations(client, retrier, new MigratorSettings(environment), clock);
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

  @Test
  void shouldFindTheRunningReindexOfASourceByItsOpaqueIdAndNotItsSlices() throws IOException {
    // given: the parent task, one of its slices, and the reindex of another index
    elasticsearch.answer(
        "GET /_tasks",
        200,
        tasks(
            task(11, "es9-migration-source", null),
            task(12, "es9-migration-source", "n1:11"),
            task(13, "es9-migration-other", null)));

    // when
    final var found = operations().findReindexTask("source");

    // then
    assertThat(found).contains("n1:11");
  }

  @Test
  void shouldFindNoReindexWhenNoneRunsForTheSource() throws IOException {
    // given
    elasticsearch.answer("GET /_tasks", 200, tasks(task(13, "es9-migration-other", null)));

    // when / then
    assertThat(operations().findReindexTask("source")).isEmpty();
  }

  private static String tasks(final String... tasks) {
    return "{\"nodes\":{\"n1\":{\"name\":\"n1\",\"tasks\":{%s}}}}"
        .formatted(String.join(",", tasks));
  }

  private static String task(final int id, final String opaqueId, final String parent) {
    final var parentField = parent == null ? "" : "\"parent_task_id\":\"" + parent + "\",";
    return """
    "n1:%d":{"node":"n1","id":%d,"type":"transport",
    "action":"indices:data/write/reindex","start_time_in_millis":0,
    "running_time_in_nanos":0,"cancellable":true,
    %s"headers":{"X-Opaque-Id":"%s"}}
    """
        .formatted(id, id, parentField, opaqueId);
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

  /** A clock that moves on by the step every time it is read. */
  private static final class SteppingClock extends Clock {
    private final Duration step;
    private Instant now = Instant.EPOCH;

    SteppingClock(final Duration step) {
      this.step = step;
    }

    @Override
    public ZoneId getZone() {
      return ZoneId.of("UTC");
    }

    @Override
    public Clock withZone(final ZoneId zone) {
      return this;
    }

    @Override
    public Instant instant() {
      final var reading = now;
      now = now.plus(step);
      return reading;
    }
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
