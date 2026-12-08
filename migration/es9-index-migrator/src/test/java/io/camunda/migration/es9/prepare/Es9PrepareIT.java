/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.prepare;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ExpandWildcard;
import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.classify.PreflightChecks;
import io.camunda.migration.es9.command.ModeResult;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.ElasticsearchClientFactory;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.es.StateStore;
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
import java.util.TreeMap;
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

/** Runs {@code prepare} against Elasticsearch 8.19 with indices that an Elasticsearch 7 created. */
final class Es9PrepareIT {

  private static final String REPOSITORY_PATH = "/snapshots";
  private static final String ES7 = "7.17.29";
  private static final String ES8 = "8.19.23";

  private static final String COPIED_OC = "zeebe-record-job_8.2.0_2023-01-01";
  private static final String COPIED_OPTIMIZE = "optimize-position-based-import-index_v3";
  private static final String DELETED_OC = "operate-user-1.2.0_";
  private static final String DELETED_OPTIMIZE = "optimize-process-instance-empty_v8";
  private static final String UNKNOWN_OUT_OF_DATE = "operate-variable-8.2.0_";
  private static final String UNKNOWN_NO_GROUP = "stray-index";
  private static final String CLOSED = "zeebe-record-closed_8.2.0_2023-01-02";
  private static final String LONG_NAME = "optimize-" + "x".repeat(240);
  private static final String RED = "zeebe-record-red_8.2.0_2023-01-03";
  private static final String SYSTEM_INDEX = ".tasks";
  private static final String UNKNOWN_STREAM = "unknown-stream";
  private static final String DELETABLE_STREAM = ".logs-deprecation.test";

  private static final String COPY_OF_COPIED_OC = "es9-migration-tmp-" + COPIED_OC;

  private static final Map<String, String> FIXTURES =
      Map.of(
          COPIED_OC, "{\"a\":1}",
          COPIED_OPTIMIZE, "{}",
          DELETED_OC, "{\"a\":1}",
          DELETED_OPTIMIZE, "{}",
          UNKNOWN_OUT_OF_DATE, "{\"a\":1}",
          UNKNOWN_NO_GROUP, "{\"a\":1}",
          CLOSED, "{}",
          LONG_NAME, "{}",
          RED, "{\"a\":1}",
          SYSTEM_INDEX, "{}");

  private static final HttpClient HTTP = HttpClient.newHttpClient();

  private static ElasticsearchContainer elasticsearch;
  private static ElasticsearchClient client;

  /** What {@code prepare} answered on the Elasticsearch 7 that the fixtures came from. */
  private static ModeResult resultOnEs7;

  @TempDir Path terminationDir;

  @BeforeAll
  static void createPre8IndicesOnEs7ThenStartEs8(@TempDir final Path repository) throws Exception {
    Files.setPosixFilePermissions(repository, PosixFilePermissions.fromString("rwxrwxrwx"));

    final var es7 = container(ES7, repository);
    es7.start();
    try {
      final var url = "http://" + es7.getHttpHostAddress();
      for (final var fixture : FIXTURES.entrySet()) {
        http("PUT", url + "/" + fixture.getKey(), "{\"settings\":{\"number_of_replicas\":0}}");
        http("PUT", url + "/" + fixture.getKey() + "/_doc/1?refresh=true", fixture.getValue());
      }
      http(
          "PUT",
          url + "/_index_template/streams",
          "{\"index_patterns\":[\""
              + UNKNOWN_STREAM
              + "\",\""
              + DELETABLE_STREAM
              + "\"],\"data_stream\":{},\"template\":{\"settings\":{\"number_of_replicas\":0}}}");
      for (final var stream : List.of(UNKNOWN_STREAM, DELETABLE_STREAM)) {
        http("PUT", url + "/_data_stream/" + stream, null);
        http(
            "POST",
            url + "/" + stream + "/_doc?refresh=true",
            "{\"@timestamp\":\"2023-01-01T00:00:00Z\"}");
      }
      http(
          "PUT",
          url + "/_snapshot/fixtures",
          "{\"type\":\"fs\",\"settings\":{\"location\":\"" + REPOSITORY_PATH + "\"}}");
      http(
          "PUT",
          url + "/_snapshot/fixtures/all?wait_for_completion=true",
          "{\"indices\":\"*," + SYSTEM_INDEX + "\",\"include_global_state\":false}");
      final var es7Client = ElasticsearchClientFactory.create(environment(es7));
      try {
        resultOnEs7 = prepare(es7Client, repository.resolve("message"));
      } finally {
        es7Client._transport().close();
      }
    } finally {
      es7.stop();
    }

    elasticsearch = container(ES8, repository);
    elasticsearch.start();
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    http(
        "PUT",
        url + "/_snapshot/fixtures",
        "{\"type\":\"fs\",\"settings\":{\"location\":\"" + REPOSITORY_PATH + "\"}}");
    client = ElasticsearchClientFactory.create(environment(elasticsearch));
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
    http(
        "DELETE",
        url + "/" + String.join(",", FIXTURES.keySet()) + "?ignore_unavailable=true",
        null);
    for (final var stream : List.of(UNKNOWN_STREAM, DELETABLE_STREAM)) {
      http("DELETE", url + "/_data_stream/" + stream, null, 404);
    }
    http("DELETE", url + "/" + COPY_OF_COPIED_OC + "?ignore_unavailable=true", null);
    http("DELETE", url + "/unrelated-index?ignore_unavailable=true", null);
    http("DELETE", url + "/" + StateStore.INDEX + "?ignore_unavailable=true", null);
    http(
        "PUT",
        url + "/_cluster/settings",
        "{\"persistent\":{\"cluster.max_shards_per_node\":null},"
            + "\"transient\":{\"cluster.max_shards_per_node\":null}}");
  }

  @Test
  void shouldReportGroupsWithWorkAndChangeNothing() throws Exception {
    // given
    restore(COPIED_OC, COPIED_OPTIMIZE, DELETED_OC, DELETED_OPTIMIZE);
    final var before = indicesWithContent();

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(terminationDir.resolve("message")).hasContent("{\"groups\":[\"oc\",\"optimize\"]}");
    assertThat(indicesWithContent()).isEqualTo(before);
  }

  @Test
  void shouldBlockAnElasticsearchBelow819() {
    // given: prepare ran against Elasticsearch 7.17.29 while the fixtures were created

    // then
    assertThat(blockedReason(resultOnEs7))
        .contains(ReasonCode.BLOCKED_PREFLIGHT.with("Elasticsearch " + ES7 + " is below 8.19"));
  }

  @Test
  void shouldWriteEmptyGroupsWhenNothingIsPre8() throws Exception {
    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(terminationDir.resolve("message")).hasContent("{\"groups\":[]}");
  }

  @Test
  void shouldBlockNonEmptyOutOfDateIndexWithoutAliasAndIndexInNoGroup() throws Exception {
    // given
    restore(UNKNOWN_OUT_OF_DATE, UNKNOWN_NO_GROUP);

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result))
        .contains(ReasonCode.UNKNOWN_INDEX.with(UNKNOWN_OUT_OF_DATE))
        .contains(ReasonCode.UNKNOWN_INDEX.with(UNKNOWN_NO_GROUP));
  }

  @Test
  void shouldBlockClosedIndex() throws Exception {
    // given
    restore(CLOSED);
    client.indices().close(c -> c.index(CLOSED));

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains(ReasonCode.CLOSED_INDEX.with(CLOSED));
  }

  @Test
  void shouldBlockTemporaryNameOver255Bytes() throws Exception {
    // given
    restore(LONG_NAME);

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains(ReasonCode.TEMPORARY_NAME_TOO_LONG.code());
  }

  @Test
  void shouldNotBlockOnFreeShardsWhenThereIsNoWork() throws Exception {
    // given: a limit one below the required free shards leaves too few, but nothing is to be
    // migrated
    limitShardsPerNode(PreflightChecks.DEFAULT_REQUIRED_FREE_SHARDS - 1);

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
  }

  @Test
  void shouldBlockWhenShardBudgetIsExceeded() throws Exception {
    // given: a limit one below the required free shards leaves too few
    restore(COPIED_OC);
    limitShardsPerNode(PreflightChecks.DEFAULT_REQUIRED_FREE_SHARDS - 1);

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains("shards are free of the limit");
  }

  @Test
  void shouldExitWithHoldReasonWhenAHoldIsSet() throws Exception {
    // given
    http(
        "PUT",
        "http://"
            + elasticsearch.getHttpHostAddress()
            + "/"
            + StateStore.INDEX
            + "/_doc/state?refresh=true",
        String.format(
            """
            {"token":"t","job":"j","outcome":"running","hold":"%s","redo":{}}\
            """,
            ReasonCode.SWAP_CONFLICT.code()));

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).startsWith(ReasonCode.HOLD_UNRESOLVED.with("swap_conflict"));
  }

  @Test
  void shouldBlockWhenFinishingAnInterruptedSwapNeedsAClosedCopy() throws Exception {
    // given: the source is gone and the copy that migrate would clone is closed
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    createCopy(true, 0);
    http("POST", url + "/" + COPY_OF_COPIED_OC + "/_close", "");

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result))
        .contains(
            ReasonCode.UNRECOVERABLE_SWAP.with(COPY_OF_COPIED_OC) + " is closed or unreadable");
  }

  @Test
  void shouldBlockWhenFinishingAnInterruptedSwapNeedsAClosedCopyAndTheSourceIsStillThere()
      throws Exception {
    // given: the swap stopped before the source was deleted, and the copy is closed
    restore(COPIED_OC);
    createCopy(true, 0);
    http(
        "POST",
        "http://" + elasticsearch.getHttpHostAddress() + "/" + COPY_OF_COPIED_OC + "/_close",
        "");

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result))
        .contains(
            ReasonCode.UNRECOVERABLE_SWAP.with(COPY_OF_COPIED_OC) + " is closed or unreadable");
  }

  @Test
  void shouldNotBlockOnAClosedCopyWhoseSwapNeverStarted() throws Exception {
    // given: migrate does not clone a copy before its swap started, so closed does not matter
    restore(COPIED_OC);
    createCopy(false, 0);
    http(
        "POST",
        "http://" + elasticsearch.getHttpHostAddress() + "/" + COPY_OF_COPIED_OC + "/_close",
        "");

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
  }

  @Test
  void shouldCountUnassignedShardsAsInUse() throws Exception {
    // given: a replica that no node can hold stays unassigned
    restore(COPIED_OC);
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/unrelated-index",
        "{\"settings\":{\"number_of_replicas\":1}}");
    final var health = client.cluster().health();
    final int inUse =
        health.activeShards() + health.initializingShards() + health.unassignedShards();
    assertThat(health.unassignedShards()).isPositive();

    // when: the limit leaves one shard less than required, and exactly the required
    limitShardsPerNode(inUse + PreflightChecks.DEFAULT_REQUIRED_FREE_SHARDS - 1);
    final var blocked = prepare();
    limitShardsPerNode(inUse + PreflightChecks.DEFAULT_REQUIRED_FREE_SHARDS);
    final var allowed = prepare();

    // then
    assertThat(blockedReason(blocked)).contains("shards are free of the limit");
    assertThat(allowed).isInstanceOf(ModeResult.Done.class);
  }

  @Test
  void shouldPreferTheTransientShardLimitOverThePersistentOne() throws Exception {
    // given: the persistent limit would allow the migration, the transient one does not
    restore(COPIED_OC);
    final var health = client.cluster().health();
    final int inUse =
        health.activeShards() + health.initializingShards() + health.unassignedShards();
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/_cluster/settings",
        String.format(
            """
            {"persistent":{"cluster.max_shards_per_node":%d},
            "transient":{"cluster.max_shards_per_node":%d}}\
            """,
            inUse + PreflightChecks.DEFAULT_REQUIRED_FREE_SHARDS,
            inUse + PreflightChecks.DEFAULT_REQUIRED_FREE_SHARDS - 1));

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains("shards are free of the limit");
  }

  @Test
  void shouldCopyANonEmptyOutOfDateIndexThatHasAnAlias() throws Exception {
    // given
    restore(UNKNOWN_OUT_OF_DATE);
    http(
        "POST",
        "http://" + elasticsearch.getHttpHostAddress() + "/_aliases",
        String.format(
            """
            {"actions":[{"add":{"index":"%s","alias":"operate-variable-alias"}}]}\
            """,
            UNKNOWN_OUT_OF_DATE));

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(terminationDir.resolve("message")).hasContent("{\"groups\":[\"oc\"]}");
  }

  @Test
  void shouldReportTheGroupOfAnIndexThatStillCarriesAMarker() throws Exception {
    // given: an ES 8 index that the swap already created, with the marker not yet removed
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/" + COPIED_OC,
        String.format(
            """
            {"settings":{"number_of_replicas":0},"mappings":{"_meta":{"es9_migration":
            {"source_name":"%s","baselines":{"0":0},"swap_started":true}}}}\
            """,
            COPIED_OC));

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(terminationDir.resolve("message")).hasContent("{\"groups\":[\"oc\"]}");
  }

  @Test
  void shouldBlockWhenSourceIsMissingNextToItsCopy() throws Exception {
    // given
    createCopy(false, 0);

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result))
        .contains(ReasonCode.UNRECOVERABLE_SWAP.with(COPIED_OC) + " is missing next to its copy");
  }

  @Test
  void shouldBlockWhenSourceChangedAfterSwapStarted() throws Exception {
    // given: the source holds one document, so its highest sequence number is 0, not 99
    restore(COPIED_OC);
    createCopy(true, 99);

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains(ReasonCode.SWAP_CONFLICT.with(COPIED_OC));
  }

  @Test
  void shouldBlockWhenAFreshNonEmptySourceFollowsASwap() throws Exception {
    // given: an ES 8 index of the same name, written to after the source was deleted
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    http("PUT", url + "/" + COPIED_OC + "/_doc/1?refresh=true", "{\"a\":1}");
    createCopy(true, 0);

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains(ReasonCode.FRESH_NONEMPTY_INDEX.with(COPIED_OC));
  }

  @Test
  void shouldReportTheGroupOfAnInterruptedCopyWithoutBlocking() throws Exception {
    // given: swap started, source unchanged: migrate rolls it forward
    restore(COPIED_OC);
    createCopy(true, 0);

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(terminationDir.resolve("message")).hasContent("{\"groups\":[\"oc\"]}");
  }

  @Test
  void shouldBlockInsteadOfFailingWhenTheSourceNextToItsCopyIsClosed() throws Exception {
    // given
    restore(COPIED_OC);
    createCopy(true, 0);
    http("POST", "http://" + elasticsearch.getHttpHostAddress() + "/" + COPIED_OC + "/_close", "");

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result))
        .contains(ReasonCode.CLOSED_INDEX.with(COPIED_OC))
        .contains(ReasonCode.SWAP_CONFLICT.with(COPIED_OC));
  }

  @Test
  void shouldNotTakeAnAliasForTheSourceNextToItsCopy() throws Exception {
    // given: the name of the source is an alias of an unrelated index
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    http("PUT", url + "/unrelated-index", "{}");
    http(
        "POST",
        url + "/_aliases",
        String.format(
            """
            {"actions":[{"add":{"index":"unrelated-index","alias":"%s"}}]}\
            """,
            COPIED_OC));
    createCopy(false, 0);

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains(ReasonCode.UNRECOVERABLE_SWAP.with(COPIED_OC));
  }

  @Test
  void shouldReportTheGroupOfACopyWithoutAnyMarker() throws Exception {
    // given
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/es9-migration-tmp-optimize-foo",
        "{}");

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(terminationDir.resolve("message")).hasContent("{\"groups\":[\"optimize\"]}");
  }

  @Test
  void shouldIgnoreACopyWhoseMarkerIsMalformed() throws Exception {
    // given
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/" + COPY_OF_COPIED_OC,
        String.format(
            """
            {"settings":{"number_of_replicas":0},"mappings":{"_meta":{"es9_migration":
            {"source_name":"%s","baselines":{"0":"not-a-number"}}}}}\
            """,
            COPIED_OC));

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
  }

  @Test
  void shouldBlockUnreadableIndex() throws Exception {
    // given: a primary shard that no node may hold leaves the index red
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    http(
        "POST",
        url + "/_snapshot/fixtures/all/_restore",
        "{\"indices\":\""
            + RED
            + "\",\"index_settings\":{\"index.routing.allocation.include._name\":\"no-such-node\"}}");
    await()
        .untilAsserted(
            () ->
                assertThat(client.cat().indices(i -> i.index(RED)).indices())
                    .singleElement()
                    .satisfies(index -> assertThat(index.health()).isEqualTo("red")));

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result))
        .contains(ReasonCode.UNKNOWN_INDEX.with(RED + " is unreadable"));
  }

  @Test
  void shouldLeaveAPre8SystemIndexToElasticsearchAndReportOptimize() throws Exception {
    // given
    restore(SYSTEM_INDEX);

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(terminationDir.resolve("message")).hasContent("{\"groups\":[\"optimize\"]}");
  }

  @Test
  void shouldNotBlockAPre8DataStreamThatMigrateDeletes() throws Exception {
    // given
    restore(DELETABLE_STREAM);

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(terminationDir.resolve("message")).hasContent("{\"groups\":[\"optimize\"]}");
  }

  @Test
  void shouldBlockAPre8DataStreamThatNoRuleCovers() throws Exception {
    // given
    restore(UNKNOWN_STREAM);

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result))
        .contains(ReasonCode.UNKNOWN_INDEX.with("data stream " + UNKNOWN_STREAM));
  }

  private static void limitShardsPerNode(final int limit) throws Exception {
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/_cluster/settings",
        "{\"persistent\":{\"cluster.max_shards_per_node\":" + limit + "}}");
  }

  private static void createCopy(final boolean swapStarted, final long baseline) throws Exception {
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/" + COPY_OF_COPIED_OC,
        String.format(
            """
            {"settings":{"number_of_shards":1,"number_of_replicas":0},"mappings":{"_meta":{"es9_migration":
            {"source_name":"%s","baselines":{"0":%d},"swap_started":%b}}}}\
            """,
            COPIED_OC, baseline, swapStarted));
  }

  private ModeResult prepare() throws IOException {
    return prepare(client, terminationDir.resolve("message"));
  }

  private static ModeResult prepare(final ElasticsearchClient client, final Path terminationLog)
      throws IOException {
    final var retry = new Retrier();
    return new PrepareExecutor(
            new ClusterInspector(client, retry),
            new StateStore(client, retry),
            new IndexClassifier(),
            PreflightChecks.DEFAULT_REQUIRED_FREE_SHARDS)
        .run(terminationLog);
  }

  private static String blockedReason(final ModeResult result) {
    assertThat(result).isInstanceOf(ModeResult.NeedsHumanUnclean.class);
    return ((ModeResult.NeedsHumanUnclean) result).reason();
  }

  /** Every index with its document count, mappings, settings and aliases. */
  private static Map<String, String> indicesWithContent() throws IOException {
    final var content = new TreeMap<String, String>();
    for (final var entry :
        client
            .indices()
            .get(g -> g.index("*").expandWildcards(ExpandWildcard.All))
            .indices()
            .entrySet()) {
      final var name = entry.getKey();
      content.put(name, client.count(c -> c.index(name)).count() + " " + entry.getValue());
    }
    return content;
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
}
