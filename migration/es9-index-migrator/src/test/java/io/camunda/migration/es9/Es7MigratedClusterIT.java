/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import io.camunda.migration.es9.es.ElasticsearchClientFactory;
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
import org.junit.jupiter.api.AfterAll;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.testcontainers.containers.BindMode;
import org.testcontainers.elasticsearch.ElasticsearchContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base of the ITs that run the migrator against Elasticsearch 8.19 with indices that an
 * Elasticsearch 7 created. A subclass calls {@link #start} from its own {@code @BeforeAll}; the
 * fixtures are restored from a snapshot, so each test picks the ones it needs with {@link
 * #restore}. The state is static, so the ITs of a JVM must not run in parallel.
 */
public abstract class Es7MigratedClusterIT {

  protected static final String ES7 = "7.17.29";
  protected static ElasticsearchContainer elasticsearch;
  protected static ElasticsearchClient client;

  private static final String REPOSITORY_PATH = "/snapshots";
  private static final String ES8 = "8.19.23";
  private static final HttpClient HTTP = HttpClient.newHttpClient();

  protected static void start(final Fixtures fixtures, final Path repository) throws Exception {
    start(fixtures, repository, es7Client -> null);
  }

  /**
   * Like {@link #start(Fixtures, Path)}, and also runs {@code onEs7} against the Elasticsearch 7
   * that the fixtures came from, before it stops.
   *
   * @return what {@code onEs7} returned
   */
  protected static <T> T start(final Fixtures fixtures, final Path repository, final OnEs7<T> onEs7)
      throws Exception {
    final T onEs7Result;
    Files.setPosixFilePermissions(repository, PosixFilePermissions.fromString("rwxrwxrwx"));

    final var es7 = container(ES7, repository);
    es7.start();
    try {
      final var url = "http://" + es7.getHttpHostAddress();
      for (final var fixture : fixtures.indices().entrySet()) {
        http(
            "PUT",
            url + "/" + fixture.getKey(),
            fixtures
                .definitions()
                .getOrDefault(fixture.getKey(), "{\"settings\":{\"number_of_replicas\":0}}"));
        if (!fixture.getValue().isEmpty()) {
          http("PUT", url + "/" + fixture.getKey() + "/_doc/1?refresh=true", fixture.getValue());
        }
      }
      if (!fixtures.streams().isEmpty()) {
        http(
            "PUT",
            url + "/_index_template/streams",
            "{\"index_patterns\":"
                + fixtures.streams().stream().map(s -> '"' + s + '"').toList()
                + ",\"priority\":500,\"data_stream\":{},\"template\":{\"settings\":{\"number_of_replicas\":0}}}");
        for (final var stream : fixtures.streams()) {
          http("PUT", url + "/_data_stream/" + stream, null);
          // epoch millis, which the built-in template of ilm-history-5 requires
          http("POST", url + "/" + stream + "/_doc?refresh=true", "{\"@timestamp\":1672531200000}");
        }
      }
      http(
          "PUT",
          url + "/_snapshot/fixtures",
          "{\"type\":\"fs\",\"settings\":{\"location\":\"" + REPOSITORY_PATH + "\"}}");
      http(
          "PUT",
          url + "/_snapshot/fixtures/all?wait_for_completion=true",
          "{\"indices\":\"" + fixtures.snapshotIndices() + "\",\"include_global_state\":false}");
      final var es7Client = ElasticsearchClientFactory.create(environment(es7));
      try {
        onEs7Result = onEs7.run(es7Client);
      } finally {
        es7Client._transport().close();
      }
    } finally {
      es7.stop();
    }

    elasticsearch = container(ES8, repository);
    elasticsearch.start();
    http(
        "PUT",
        elasticsearchUrl() + "/_snapshot/fixtures",
        "{\"type\":\"fs\",\"settings\":{\"location\":\"" + REPOSITORY_PATH + "\"}}");
    client = ElasticsearchClientFactory.create(environment(elasticsearch));
    return onEs7Result;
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

  /** Settings that see only the given variables, not those of the shell the test runs in. */
  protected static MigratorSettings settings(final Map<String, Object> variables) {
    final var environment = new StandardEnvironment();
    environment
        .getPropertySources()
        .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
    environment.getPropertySources().addFirst(new MapPropertySource("test", variables));
    return new MigratorSettings(environment);
  }

  protected static String elasticsearchUrl() {
    return "http://" + elasticsearch.getHttpHostAddress();
  }

  protected static void restore(final String... indices) throws Exception {
    http(
        "POST",
        elasticsearchUrl() + "/_snapshot/fixtures/all/_restore?wait_for_completion=true",
        "{\"indices\":\"" + String.join(",", indices) + "\"}");
  }

  protected static void http(final String method, final String url, final String body)
      throws Exception {
    http(method, url, body, null);
  }

  /** Fails unless the status is below 300 or equals {@code tolerated}. */
  protected static void http(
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

  private static ElasticsearchContainer container(final String version, final Path repository) {
    return TestSearchContainers.createElasticsearchContainer(
            DockerImageName.parse("docker.elastic.co/elasticsearch/elasticsearch").withTag(version))
        .withEnv("path.repo", REPOSITORY_PATH)
        // the disk monitor of ES releases a read_only_allow_delete block on its own at every update
        .withEnv("cluster.info.update.interval", "1h")
        .withFileSystemBind(repository.toString(), REPOSITORY_PATH, BindMode.READ_WRITE);
  }

  private static StandardEnvironment environment(final ElasticsearchContainer container) {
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
                    "http://" + container.getHttpHostAddress())));
    return environment;
  }

  /** Something to run against the Elasticsearch 7 that the fixtures came from. */
  @FunctionalInterface
  protected interface OnEs7<T> {
    T run(ElasticsearchClient es7Client) throws Exception;
  }

  /**
   * What ES 7 creates before the snapshot.
   *
   * @param indices index name to its one document, or an empty string for an index without one
   * @param streams data streams, each with one document
   * @param snapshotIndices the indices pattern of the snapshot
   */
  public record Fixtures(
      Map<String, String> indices,
      List<String> streams,
      String snapshotIndices,
      Map<String, String> definitions) {

    /** Fixtures whose indices are created with default settings and mappings. */
    public Fixtures(
        final Map<String, String> indices,
        final List<String> streams,
        final String snapshotIndices) {
      this(indices, streams, snapshotIndices, Map.of());
    }
  }
}
