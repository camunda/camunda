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
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.ErrorResponse;
import co.elastic.clients.elasticsearch._types.ExpandWildcard;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.json.JsonpMapper;
import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.Endpoint;
import co.elastic.clients.transport.TransportOptions;
import io.camunda.migration.es9.Es7MigratedClusterIT;
import io.camunda.migration.es9.classify.PreflightChecks;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.Retrier;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the copy of {@code migrate} against Elasticsearch 8.19 with ES 7-created indices. */
final class Es9MigrateCopyIT extends Es7MigratedClusterIT {

  private static final String DATED = "zeebe-record-job_8.2.0_2023-01-01";
  private static final String ALIAS = "es9-copy-test-alias";
  private static final String POLICY = "es9-copy-test-policy";
  private static final int FIRST_ES8_VERSION = 8_000_000;

  @BeforeAll
  static void createPre8IndicesOnEs7ThenStartEs8(@TempDir final Path repository) throws Exception {
    start(new Fixtures(Map.of(DATED, "{\"a\":1}"), List.of(), DATED), repository);
  }

  @AfterEach
  void removeEverythingTheTestAdded() throws Exception {
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    http("DELETE", url + "/" + DATED + "?ignore_unavailable=true", null);
    http(
        "DELETE",
        url + "/" + PreflightChecks.TMP_PREFIX + DATED + "?ignore_unavailable=true",
        null);
    http("DELETE", url + "/_ilm/policy/" + POLICY, null, 404);
  }

  @Test
  void shouldRewriteTheIndexAsAnEs8IndexThatKeepsAliasesBlocksIlmAndAge() throws Exception {
    // given
    final var url = "http://" + elasticsearch.getHttpHostAddress();
    restore(DATED);
    http(
        "PUT",
        url + "/_ilm/policy/" + POLICY,
        """
        {"policy":{"phases":{"delete":{"min_age":"100000d","actions":{"delete":{}}}}}}\
        """);
    http(
        "PUT",
        url + "/" + DATED + "/_settings",
        """
        {"index.lifecycle.name":"%s","index.blocks.read_only_allow_delete":true}\
        """
            .formatted(POLICY));
    http(
        "POST",
        url + "/_aliases",
        """
        {"actions":[{"add":{"index":"%s","alias":"%s","is_hidden":true,"routing":"r1"}}]}\
        """
            .formatted(DATED, ALIAS));
    final var before = state(DATED);
    assertThat(createdVersion(before)).isLessThan(FIRST_ES8_VERSION);

    // when
    final var copied = copier().copy(DATED);

    // then
    assertThat(copied).isTrue();
    final var after = state(DATED);
    assertThat(createdVersion(after)).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(after.aliases()).containsOnlyKeys(ALIAS);
    assertThat(after.aliases().get(ALIAS).isHidden()).isTrue();
    assertThat(after.aliases().get(ALIAS).indexRouting()).isEqualTo("r1");
    assertThat(after.settings().index().blocks().readOnlyAllowDelete()).isTrue();
    assertThat(after.settings().index().blocks().write()).isNotEqualTo(true);
    assertThat(after.settings().index().lifecycle().name()).isEqualTo(POLICY);
    assertThat(after.settings().index().lifecycle().originationDate())
        .isEqualTo(Long.valueOf(before.settings().index().creationDate()));
    assertThat(after.mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(propertiesJson(after)).isEqualTo(propertiesJson(before));
    assertThat(after.mappings().dynamic()).isEqualTo(before.mappings().dynamic());
    assertThat(after.settings().index().numberOfShards())
        .isEqualTo(before.settings().index().numberOfShards());
    assertThat(after.settings().index().numberOfReplicas())
        .isEqualTo(before.settings().index().numberOfReplicas());
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldGiveUpAndLeaveTheIndexAloneWhenItChangesDuringTheCopy() throws Exception {
    // given: the source takes a write whenever the copy polls its reindex task, which is after the
    // baselines were read and before the first verification
    restore(DATED);
    final var writingTransport =
        new HookedTransport(
            client._transport(),
            "es/tasks.get",
            () -> client.index(i -> i.index(DATED).document(Map.of("a", 2))));

    // when
    final var copied = copier(new ElasticsearchClient(writingTransport)).copy(DATED);

    // then
    assertThat(copied).isFalse();
    assertThat(createdVersion(state(DATED))).isLessThan(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldKeepWaitingForTheReindexWhenAWaitSliceRunsOut() throws Exception {
    // given: the first wait on the reindex task is answered the way Elasticsearch answers a wait
    // that ran out before the task completed
    restore(DATED);
    final var sliceRunsOut = new AtomicBoolean(true);
    final var waitingTransport =
        new HookedTransport(
            client._transport(),
            "es/tasks.get",
            () -> {
              if (sliceRunsOut.getAndSet(false)) {
                throw new ElasticsearchException(
                    "es/tasks.get",
                    ErrorResponse.of(
                        e ->
                            e.status(500)
                                .error(
                                    er ->
                                        er.type("timeout_exception")
                                            .reason("timed out after [20s/20000ms]"))));
              }
            });

    // when
    final var copied = copier(new ElasticsearchClient(waitingTransport)).copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(sliceRunsOut).isFalse();
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldRedoTheCopyWhenTheSourceChangesAfterTheFirstVerification() throws Exception {
    // given: the source takes one write when the copy blocks the temp copy, which is after the
    // first verification passed and before the second one; the second attempt starts clean
    restore(DATED);
    final var blockCalls = new AtomicInteger();
    final var writingTransport =
        new HookedTransport(
            client._transport(),
            "es/indices.put_settings",
            () -> {
              // the first call sets the replicas of the temp copy, the second one blocks it
              if (blockCalls.incrementAndGet() == 2) {
                client.index(i -> i.index(DATED).document(Map.of("a", 2)));
              }
            });

    // when
    final var copied = copier(new ElasticsearchClient(writingTransport)).copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(blockCalls).hasValueGreaterThan(2);
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(2);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldGiveUpAndLeaveTheIndexAloneWhenItChangesAfterTheFirstVerificationOnBothAttempts()
      throws Exception {
    // given: the source takes a write every time the copy blocks the temp copy, once per attempt
    restore(DATED);
    final var blockCalls = new AtomicInteger();
    final var writingTransport =
        new HookedTransport(
            client._transport(),
            "es/indices.put_settings",
            () -> {
              // the odd calls set the replicas of the temp copy, the even ones block it
              final var call = blockCalls.incrementAndGet();
              if (call % 2 == 0) {
                client.index(i -> i.index(DATED).document(Map.of("a", call)));
              }
            });

    // when
    final var copied = copier(new ElasticsearchClient(writingTransport)).copy(DATED);

    // then
    assertThat(copied).isFalse();
    assertThat(blockCalls).hasValue(4);
    assertThat(createdVersion(state(DATED))).isLessThan(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  private static IndexCopier copier() {
    return copier(client);
  }

  private static IndexCopier copier(final ElasticsearchClient copyClient) {
    final var retrier = new Retrier();
    return new IndexCopier(
        copyClient,
        retrier,
        new ClusterInspector(copyClient, retrier),
        new IndexDeleter(copyClient, retrier));
  }

  private static IndexState state(final String index) throws IOException {
    return client.indices().get(g -> g.index(index)).get(index);
  }

  private static Map<String, String> propertiesJson(final IndexState state) {
    final var json = new TreeMap<String, String>();
    state.mappings().properties().forEach((name, p) -> json.put(name, JsonpUtils.toString(p)));
    return json;
  }

  private static int createdVersion(final IndexState state) {
    return Integer.parseInt(state.settings().index().version().created());
  }

  private static List<String> existing() throws IOException {
    return client
        .indices()
        .get(g -> g.index("*").expandWildcards(ExpandWildcard.All))
        .indices()
        .keySet()
        .stream()
        .filter(n -> !n.startsWith("."))
        .toList();
  }

  /** Runs an action before every request to one endpoint, then sends the request on. */
  private record HookedTransport(
      ElasticsearchTransport delegate, String endpointId, IoAction action)
      implements ElasticsearchTransport {

    @Override
    public <RequestT, ResponseT, ErrorT> ResponseT performRequest(
        final RequestT request,
        final Endpoint<RequestT, ResponseT, ErrorT> endpoint,
        final TransportOptions options)
        throws IOException {
      if (endpointId.equals(endpoint.id())) {
        action.run();
      }
      return delegate.performRequest(request, endpoint, options);
    }

    @Override
    public <RequestT, ResponseT, ErrorT> CompletableFuture<ResponseT> performRequestAsync(
        final RequestT request,
        final Endpoint<RequestT, ResponseT, ErrorT> endpoint,
        final TransportOptions options) {
      return delegate.performRequestAsync(request, endpoint, options);
    }

    @Override
    public JsonpMapper jsonpMapper() {
      return delegate.jsonpMapper();
    }

    @Override
    public TransportOptions options() {
      return delegate.options();
    }

    @Override
    public void close() throws IOException {
      delegate.close();
    }
  }

  @FunctionalInterface
  private interface IoAction {
    void run() throws IOException;
  }
}
