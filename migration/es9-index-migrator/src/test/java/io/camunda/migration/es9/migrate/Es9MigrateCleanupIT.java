/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ExpandWildcard;
import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.ElasticsearchClientFactory;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.model.Group;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.testcontainers.containers.BindMode;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

/** Runs the cleanup of {@code migrate} against Elasticsearch 8.19 with ES 7-created indices. */
final class Es9MigrateCleanupIT {

  private static final String REPOSITORY_PATH = "/snapshots";
  private static final String ES7 = "7.17.29";
  private static final String ES8 = "8.19.23";

  private static final String LISTED = "operate-user-1.2.0_";
  private static final String LISTED_EMPTY = "tasklist-process-8.4.0_";
  private static final String OUT_OF_DATE_EMPTY = "operate-variable-8.2.0_";
  private static final String OUT_OF_DATE_NON_EMPTY = "operate-incident-8.2.0_";
  private static final String COPIED_OC = "zeebe-record-job_8.2.0_2023-01-01";
  private static final String EMPTY_PROCESS_INSTANCE = "optimize-process-instance-empty_v8";
  private static final String FULL_PROCESS_INSTANCE = "optimize-process-instance-full_v8";
  private static final String ILM_STREAM = "ilm-history-5";
  private static final String DEPRECATION_STREAM = ".logs-deprecation.test";
  private static final String UNKNOWN_STREAM = "unknown-stream";

  /** Post-8 indices created on ES 8 itself. */
  private static final String POST8_LISTED = "operate-metric-8.3.0_";

  private static final String POST8_OUT_OF_DATE_EMPTY = "operate-job-7.0.0_";

  private static final List<String> STREAMS =
      List.of(ILM_STREAM, DEPRECATION_STREAM, UNKNOWN_STREAM);

  /** Fixture index to its document, or null for an empty index. */
  private static final Map<String, String> FIXTURES =
      Map.of(
          LISTED, "{\"a\":1}",
          LISTED_EMPTY, "",
          OUT_OF_DATE_EMPTY, "",
          OUT_OF_DATE_NON_EMPTY, "{\"a\":1}",
          COPIED_OC, "{\"a\":1}",
          EMPTY_PROCESS_INSTANCE, "",
          FULL_PROCESS_INSTANCE, "{\"a\":1}");

  private static final HttpClient HTTP = HttpClient.newHttpClient();

  private static ElasticsearchContainer elasticsearch;
  private static ElasticsearchClient client;

  @BeforeAll
  static void createPre8IndicesOnEs7ThenStartEs8(@TempDir final Path repository) throws Exception {
    Files.setPosixFilePermissions(repository, PosixFilePermissions.fromString("rwxrwxrwx"));

    final var es7 = container(ES7, repository);
    es7.start();
    try {
      final var url = "http://" + es7.getHttpHostAddress();
      for (final var fixture : FIXTURES.entrySet()) {
        http("PUT", url + "/" + fixture.getKey(), "{\"settings\":{\"number_of_replicas\":0}}");
        if (!fixture.getValue().isEmpty()) {
          http("PUT", url + "/" + fixture.getKey() + "/_doc/1?refresh=true", fixture.getValue());
        }
      }
      http(
          "PUT",
          url + "/_index_template/streams",
          "{\"index_patterns\":"
              + STREAMS.stream().map(s -> '"' + s + '"').toList()
              + ",\"priority\":500,\"data_stream\":{},\"template\":{\"settings\":{\"number_of_replicas\":0}}}");
      for (final var stream : STREAMS) {
        http("PUT", url + "/_data_stream/" + stream, null);
        http("POST", url + "/" + stream + "/_doc?refresh=true", "{\"@timestamp\":1672531200000}");
      }
      http(
          "PUT",
          url + "/_snapshot/fixtures",
          "{\"type\":\"fs\",\"settings\":{\"location\":\"" + REPOSITORY_PATH + "\"}}");
      http(
          "PUT",
          url + "/_snapshot/fixtures/all?wait_for_completion=true",
          "{\"indices\":\"*\",\"include_global_state\":false}");
    } finally {
      es7.stop();
    }

    elasticsearch = container(ES8, repository);
    elasticsearch.start();
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/_snapshot/fixtures",
        "{\"type\":\"fs\",\"settings\":{\"location\":\"" + REPOSITORY_PATH + "\"}}");
    client = ElasticsearchClientFactory.create(environment());
  }

  @AfterAll
  static void stopElasticsearch() throws IOException {
    if (client != null) {
      client._transport().close();
    }
    if (elasticsearch != null) {
      elasticsearch.stop();
    }
  }

  @AfterEach
  void removeEverythingTheTestAdded() throws Exception {
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    for (final var stream : STREAMS) {
      http("DELETE", url + "/_data_stream/" + stream, null, 404);
    }
    final var indices = new TreeSet<>(FIXTURES.keySet());
    indices.addAll(List.of(POST8_LISTED, POST8_OUT_OF_DATE_EMPTY));
    http("DELETE", url + "/" + String.join(",", indices) + "?ignore_unavailable=true", null);
  }

  @Test
  void shouldDeleteListedAndEmptyOutOfDateIndicesOfTheOcGroupOnly() throws Exception {
    // given
    restore(
        LISTED,
        LISTED_EMPTY,
        OUT_OF_DATE_EMPTY,
        OUT_OF_DATE_NON_EMPTY,
        COPIED_OC,
        EMPTY_PROCESS_INSTANCE,
        FULL_PROCESS_INSTANCE);

    // when
    final var cleanup = cleanup(Group.OC);

    // then
    assertThat(cleanup.indices())
        .containsExactlyInAnyOrder(LISTED, LISTED_EMPTY, OUT_OF_DATE_EMPTY);
    assertThat(existing())
        .containsExactlyInAnyOrder(
            OUT_OF_DATE_NON_EMPTY, COPIED_OC, EMPTY_PROCESS_INSTANCE, FULL_PROCESS_INSTANCE);
  }

  @Test
  void shouldLeavePost8IndicesAloneEvenOnTheCleanupList() throws Exception {
    // given
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    http("PUT", url + "/" + POST8_LISTED, "{}");
    http("PUT", url + "/" + POST8_OUT_OF_DATE_EMPTY, "{}");

    // when
    final var cleanup = cleanup(Group.OC);

    // then
    assertThat(cleanup.indices()).isEmpty();
    assertThat(existing()).containsExactlyInAnyOrder(POST8_LISTED, POST8_OUT_OF_DATE_EMPTY);
  }

  @Test
  void shouldDeleteEmptyProcessInstanceIndicesAndOldStreamsOfTheOptimizeGroupOnly()
      throws Exception {
    // given
    restore(
        LISTED,
        EMPTY_PROCESS_INSTANCE,
        FULL_PROCESS_INSTANCE,
        ILM_STREAM,
        DEPRECATION_STREAM,
        UNKNOWN_STREAM);

    // when
    final var cleanup = cleanup(Group.OPTIMIZE);

    // then
    assertThat(cleanup.indices()).containsExactly(EMPTY_PROCESS_INSTANCE);
    assertThat(cleanup.streams()).containsExactlyInAnyOrder(ILM_STREAM, DEPRECATION_STREAM);
    assertThat(cleanup.unknownStreams()).containsExactly(UNKNOWN_STREAM);
    assertThat(existing()).containsExactlyInAnyOrder(LISTED, FULL_PROCESS_INSTANCE);
    assertThat(streams()).containsExactly(UNKNOWN_STREAM);
  }

  @Test
  void shouldNotTreatADeleteOfAGoneIndexOrStreamAsAnError() throws Exception {
    // given
    final var deleter = new IndexDeleter(client, new Retrier());

    // when
    deleter.deleteIndex(LISTED);
    deleter.deleteDataStream(ILM_STREAM);

    // then
    assertThat(existing()).isEmpty();
  }

  private static MigrateExecutor.Cleanup cleanup(final Group group) throws IOException {
    final var executor = executor();
    return executor.cleanup(group, executor.classify());
  }

  private static MigrateExecutor executor() {
    final var retrier = new Retrier();
    return new MigrateExecutor(
        new ClusterInspector(client, retrier),
        new IndexDeleter(client, retrier),
        new IndexClassifier());
  }

  private static List<String> existing() throws IOException {
    return client
        .indices()
        .get(g -> g.index("*").expandWildcards(ExpandWildcard.All))
        .indices()
        .keySet()
        .stream()
        .filter(n -> !n.startsWith(".") && !n.startsWith("es9-"))
        .toList();
  }

  private static List<String> streams() throws IOException {
    return client
        .indices()
        .getDataStream(g -> g.name("*").expandWildcards(ExpandWildcard.All))
        .dataStreams()
        .stream()
        .map(s -> s.name())
        .filter(STREAMS::contains)
        .toList();
  }

  private static void restore(final String... indices) throws Exception {
    http(
        "POST",
        "http://"
            + elasticsearch.getHttpHostAddress()
            + "/_snapshot/fixtures/all/_restore?wait_for_completion=true",
        "{\"indices\":\"" + String.join(",", indices) + "\"}");
  }

  private static ElasticsearchContainer container(final String version, final Path repository) {
    return TestSearchContainers.createElasticsearchContainer(
            DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch").withTag(version))
        .withEnv("path.repo", REPOSITORY_PATH)
        .withFileSystemBind(repository.toString(), REPOSITORY_PATH, BindMode.READ_WRITE);
  }

  private static void http(final String method, final String url, final String body)
      throws Exception {
    http(method, url, body, null);
  }

  /** Fails unless the status is below 300 or equals {@code tolerated}. */
  private static void http(
      final String method, final String url, final String body, final Integer tolerated)
      throws Exception {
    final var request =
        HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/json")
            .method(method, body == null ? BodyPublishers.noBody() : BodyPublishers.ofString(body))
            .build();
    final var response = HTTP.send(request, BodyHandlers.ofString());
    if (tolerated != null && response.statusCode() == tolerated) {
      return;
    }
    assertThat(response.statusCode()).as("%s %s: %s", method, url, response.body()).isLessThan(300);
  }

  private static StandardEnvironment environment() {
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
                    "http://" + elasticsearch.getHttpHostAddress())));
    return environment;
  }
}
