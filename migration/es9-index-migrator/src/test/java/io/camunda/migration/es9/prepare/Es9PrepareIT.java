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
import io.camunda.migration.es9.Es7MigratedClusterIT;
import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.command.ModeResult;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.es.StateStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs {@code prepare} against Elasticsearch 8.19 with indices that an Elasticsearch 7 created. */
final class Es9PrepareIT extends Es7MigratedClusterIT {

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

  /** What {@code prepare} answered on the Elasticsearch 7 that the fixtures came from. */
  private static ModeResult resultOnEs7;

  @TempDir Path terminationDir;

  @BeforeAll
  static void createPre8IndicesOnEs7ThenStartEs8(@TempDir final Path repository) throws Exception {
    resultOnEs7 =
        start(
            new Fixtures(FIXTURES, List.of(UNKNOWN_STREAM, DELETABLE_STREAM), "*," + SYSTEM_INDEX),
            repository,
            es7Client -> prepare(es7Client, repository.resolve("message")));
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
        "{\"persistent\":{\"cluster.max_shards_per_node\":null}}");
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
  void shouldBlockWhenShardBudgetIsExceeded() throws Exception {
    // given: the margin is 50 shards, so a limit of 51 leaves a budget of one shard
    restore(COPIED_OC);
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/_cluster/settings",
        "{\"persistent\":{\"cluster.max_shards_per_node\":51}}");

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains("shards, above the limit");
  }

  @Test
  void shouldNotBlockOnTheMarginWhenThereIsNothingToCopy() throws Exception {
    // given: a limit of 51 leaves a budget of one shard, and the migration adds none
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/_cluster/settings",
        "{\"persistent\":{\"cluster.max_shards_per_node\":51}}");

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
  }

  @Test
  void shouldBlockWhenFinishingAnInterruptedSwapNeedsMoreShardsThanTheLimitAllows()
      throws Exception {
    // given: the source is gone, so migrate clones the copy again, which doubles its one shard
    createCopy(true, 0);
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/_cluster/settings",
        "{\"persistent\":{\"cluster.max_shards_per_node\":51}}");

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains("shards, above the limit");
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
  void shouldNotCountTheSourceTwiceWhenFinishingAnInterruptedSwapReplacesIt() throws Exception {
    // given: the unchanged source is deleted and its copy cloned, so the shards never exceed
    // those in use now, but copying the source again would
    restore(COPIED_OC);
    createCopy(true, 0);
    final var health = client.cluster().health();
    limitShardsPerNode(
        health.activeShards() + health.initializingShards() + health.unassignedShards() + 50);

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
  }

  @Test
  void shouldCreditAnEmptySourceThatTheCloneReplaces() throws Exception {
    // given: an empty source of one shard is recreated and replaced by a copy of one shard
    createEmptySourceWithOneShard();
    createCopy(true, 0, 1);
    limitShardsPerNode(51);

    // when
    final var result = prepare();

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
  }

  @Test
  void shouldBlockWhenTheCloneOfAnInterruptedSwapIsLargerThanTheEmptySourceItReplaces()
      throws Exception {
    // given: an empty source of one shard is recreated and replaced by a copy of two shards
    createEmptySourceWithOneShard();
    createCopy(true, 0, 2);
    limitShardsPerNode(51);

    // when
    final var result = prepare();

    // then
    assertThat(blockedReason(result)).contains("shards, above the limit");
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

  private static void createEmptySourceWithOneShard() throws Exception {
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/" + COPIED_OC,
        "{\"settings\":{\"number_of_shards\":1,\"number_of_replicas\":0}}");
  }

  private static void limitShardsPerNode(final int limit) throws Exception {
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/_cluster/settings",
        "{\"persistent\":{\"cluster.max_shards_per_node\":" + limit + "}}");
  }

  private static void createCopy(final boolean swapStarted, final long baseline) throws Exception {
    createCopy(swapStarted, baseline, 1);
  }

  private static void createCopy(final boolean swapStarted, final long baseline, final int shards)
      throws Exception {
    http(
        "PUT",
        "http://" + elasticsearch.getHttpHostAddress() + "/" + COPY_OF_COPIED_OC,
        String.format(
            """
            {"settings":{"number_of_shards":%d,"number_of_replicas":0},"mappings":{"_meta":{"es9_migration":
            {"source_name":"%s","baselines":{"0":%d},"swap_started":%b}}}}\
            """,
            shards, COPIED_OC, baseline, swapStarted));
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
            new IndexClassifier())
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
}
