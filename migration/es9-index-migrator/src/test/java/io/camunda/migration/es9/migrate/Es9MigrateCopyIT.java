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
import co.elastic.clients.elasticsearch.cluster.HealthRequest;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.elasticsearch.indices.PutMappingRequest;
import co.elastic.clients.json.JsonpMapper;
import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.Endpoint;
import co.elastic.clients.transport.TransportOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.migration.es9.Es7MigratedClusterIT;
import io.camunda.migration.es9.classify.PreflightChecks;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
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

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String DATED = "zeebe-record-job_8.2.0_2023-01-01";
  private static final String ALIAS = "es9-copy-test-alias";
  private static final String POLICY = "es9-copy-test-policy";
  private static final int FIRST_ES8_VERSION = 8_000_000;

  @BeforeAll
  static void createPre8IndicesOnEs7ThenStartEs8(@TempDir final Path repository) throws Exception {
    // two shards and a strict mapping, so that a temp copy that Elasticsearch creates on its own
    // while reindexing cannot be mistaken for one created from the source
    final var definition =
        """
        {"settings":{"number_of_shards":2,"number_of_replicas":0},
         "mappings":{"dynamic":"strict","properties":{"a":{"type":"keyword"}}}}\
        """;
    start(
        new Fixtures(Map.of(DATED, "{\"a\":\"1\"}"), List.of(), DATED, Map.of(DATED, definition)),
        repository);
  }

  @AfterEach
  void removeEverythingTheTestAdded() throws Exception {
    final var url = elasticsearchUrl();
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
    addIlmBlockAndAlias();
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
            request -> client.index(i -> i.index(DATED).document(Map.of("a", "2"))));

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
            request -> {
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
            request -> {
              // the first call sets the replicas of the temp copy, the second one blocks it
              if (blockCalls.incrementAndGet() == 2) {
                client.index(i -> i.index(DATED).document(Map.of("a", "2")));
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
            request -> {
              // the odd calls set the replicas of the temp copy, the even ones block it
              final var call = blockCalls.incrementAndGet();
              if (call % 2 == 0) {
                client.index(i -> i.index(DATED).document(Map.of("a", "w" + call)));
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

  @Test
  void shouldCopyAnOverwriteThatIsNotRefreshedYet() throws Exception {
    // given: an acknowledged overwrite that no refresh has made searchable
    restore(DATED);
    final var url = elasticsearchUrl();
    http("PUT", url + "/" + DATED + "/_settings", "{\"index.refresh_interval\":\"-1\"}");
    final var id = client.search(r -> r.index(DATED), Map.class).hits().hits().getFirst().id();
    client.index(i -> i.index(DATED).id(id).document(Map.of("a", "2")));

    // when
    final var copied = copier().copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(client.get(g -> g.index(DATED).id(id), Map.class).source()).containsEntry("a", "2");
  }

  @Test
  void shouldKeepWaitingForGreenWhenAWaitSliceRunsOut() throws Exception {
    // given: the temp copy is yellow for the first wait, so that Elasticsearch answers it with
    // timed_out=true after the slice, and green again for the second
    restore(DATED);
    final var tmp = PreflightChecks.TMP_PREFIX + DATED;
    final var waits = new AtomicInteger();
    final var waitingTransport =
        new HookedTransport(
            client._transport(),
            "es/cluster.health",
            request -> {
              if (((HealthRequest) request).index().contains(tmp) && waits.incrementAndGet() <= 2) {
                final var replicas = waits.get() == 1 ? "1" : "0";
                client
                    .indices()
                    .putSettings(p -> p.index(tmp).settings(s -> s.numberOfReplicas(replicas)));
              }
            });

    // when
    final var copied = copier(new ElasticsearchClient(waitingTransport)).copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(waits).hasValueGreaterThanOrEqualTo(2);
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldRecordWhatTheSourceNeedsBackInTheMarkerAsTheCopyProgresses() throws Exception {
    // given
    addIlmBlockAndAlias();
    final var creationDate = String.valueOf(state(DATED).settings().index().creationDate());
    final var tmp = PreflightChecks.TMP_PREFIX + DATED;
    final var writes = new ArrayList<MarkerWrite>();
    final var spyingTransport =
        new HookedTransport(
            client._transport(),
            "es/indices.put_mapping",
            request -> {
              final var put = (PutMappingRequest) request;
              final var marker = put.meta().get(TmpCopy.Marker.KEY);
              writes.add(
                  new MarkerWrite(
                      put.index().get(0),
                      marker == null ? null : JSON.readTree(marker.toJson().toString())));
            });

    // when
    final var copied = copier(new ElasticsearchClient(spyingTransport)).copy(DATED);

    // then: the temp copy is marked three times, and the marker is gone from the source at the end
    assertThat(copied).isTrue();
    assertThat(writes).hasSize(4);
    assertThat(writes.stream().map(MarkerWrite::index)).containsExactly(tmp, tmp, tmp, DATED);
    final var created = writes.get(0).marker();
    final var copyComplete = writes.get(1).marker();
    final var swapStarted = writes.get(2).marker();
    assertThat(writes.get(3).marker()).isNull();

    assertThat(created.get(TmpCopy.Marker.SOURCE_NAME).asText()).isEqualTo(DATED);
    assertThat(created.get(TmpCopy.Marker.BASELINES).size()).isEqualTo(2);
    assertThat(created.get(TmpCopy.Marker.COPY_COMPLETE).asBoolean()).isFalse();
    assertThat(created.get(TmpCopy.Marker.SWAP_STARTED).asBoolean()).isFalse();
    assertThat(created.has(TmpCopy.Marker.ALIASES)).isFalse();

    assertThat(copyComplete.get(TmpCopy.Marker.COPY_COMPLETE).asBoolean()).isTrue();
    assertThat(copyComplete.get(TmpCopy.Marker.SWAP_STARTED).asBoolean()).isFalse();
    assertThat(swapStarted.get(TmpCopy.Marker.COPY_COMPLETE).asBoolean()).isTrue();
    assertThat(swapStarted.get(TmpCopy.Marker.SWAP_STARTED).asBoolean()).isTrue();

    for (final var marker : List.of(copyComplete, swapStarted)) {
      assertThat(marker.get(TmpCopy.Marker.SOURCE_NAME).asText()).isEqualTo(DATED);
      assertThat(marker.get(TmpCopy.Marker.BASELINES))
          .isEqualTo(created.get(TmpCopy.Marker.BASELINES));
      assertThat(marker.get(TmpCopy.Marker.DOC_COUNT).asLong()).isEqualTo(1);
      assertThat(marker.get(TmpCopy.Marker.ALIASES).get(ALIAS).get("index_routing").asText())
          .isEqualTo("r1");
      assertThat(
              marker.get(TmpCopy.Marker.BLOCKS).get("index.blocks.read_only_allow_delete").asText())
          .isEqualTo("true");
      assertThat(marker.get(TmpCopy.Marker.LIFECYCLE).get("index.lifecycle.name").asText())
          .isEqualTo(POLICY);
      // the source has no origination date of its own, the clone falls back to its creation date
      assertThat(
              marker.get(TmpCopy.Marker.LIFECYCLE).get("index.lifecycle.origination_date").asText())
          .isEqualTo(creationDate);
    }
  }

  /** Gives the restored index an ILM policy, a block and a hidden routed alias. */
  private void addIlmBlockAndAlias() throws Exception {
    final var url = elasticsearchUrl();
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

  private record MarkerWrite(String index, JsonNode marker) {}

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
        action.run(request);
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
    void run(Object request) throws IOException;
  }
}
