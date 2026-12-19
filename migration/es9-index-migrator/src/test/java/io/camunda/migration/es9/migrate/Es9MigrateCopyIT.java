/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ExpandWildcard;
import co.elastic.clients.elasticsearch._types.HealthStatus;
import co.elastic.clients.elasticsearch._types.Slices;
import co.elastic.clients.elasticsearch._types.SlicesCalculation;
import co.elastic.clients.elasticsearch.cluster.HealthRequest;
import co.elastic.clients.elasticsearch.indices.CreateIndexRequest;
import co.elastic.clients.elasticsearch.indices.DeleteIndexRequest;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.elasticsearch.indices.PutMappingRequest;
import co.elastic.clients.json.JsonpMapper;
import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.transport.ElasticsearchTransport;
import co.elastic.clients.transport.Endpoint;
import co.elastic.clients.transport.TransportOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.camunda.migration.es9.Es7MigratedClusterIT;
import io.camunda.migration.es9.MigratorSettings;
import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.command.ModeResult;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.IlmControl;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.IndexOperations;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.es.StateStore;
import io.camunda.migration.es9.es.SupersededException;
import io.camunda.migration.es9.es.SystemFeatureMigrator;
import io.camunda.migration.es9.es.TestFences;
import io.camunda.migration.es9.model.Group;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the copy of {@code migrate} against Elasticsearch 8.19 with ES 7-created indices. */
final class Es9MigrateCopyIT extends Es7MigratedClusterIT {

  private static final ObjectMapper JSON = new ObjectMapper();

  private static final Map<String, Object> QUICKLY_NOT_GREEN =
      Map.of(
          MigratorSettings.WAIT_SLICE_VARIABLE,
          "200ms",
          MigratorSettings.GREEN_TIMEOUT_VARIABLE,
          "20s");

  private static final String DATED = "zeebe-record-job_8.2.0_2023-01-01";
  private static final String JOB = "job";
  private static final String ALIAS = "es9-copy-test-alias";
  private static final String POLICY = "es9-copy-test-policy";
  private static final int FIRST_ES8_VERSION = 8_000_000;

  private final List<ElasticsearchClient> dyingPods = new ArrayList<>();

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
    for (final var dead : dyingPods) {
      dead.close();
    }
    dyingPods.clear();
    final var url = elasticsearchUrl();
    http("DELETE", url + "/" + DATED + "?ignore_unavailable=true", null);
    http("DELETE", url + "/" + TmpCopy.tmpName(DATED) + "?ignore_unavailable=true", null);
    // a redo counted by one test must not leak into the next
    http("DELETE", url + "/" + StateStore.INDEX + "?ignore_unavailable=true", null);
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
  void shouldNotRedoTheCopyAgainInARetriedPodOfTheSameJob() throws Exception {
    // given: a pod of the job that already used the redo of the index on a failed verification
    restore(DATED);
    final var firstPod = TestFences.acquired(client, JOB);
    firstPod.write(doc -> doc.withRedoOf(DATED));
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

    // when: the retried pod fails the verification once
    final var copied = copier(new ElasticsearchClient(writingTransport)).copy(DATED);

    // then: it keeps the redo count and gives up without a second attempt
    assertThat(copied).isFalse();
    assertThat(blockCalls).hasValue(2);
    assertThat(TestFences.acquired(client, JOB).state().redo()).containsEntry(DATED, 1);
    assertThat(createdVersion(state(DATED))).isLessThan(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldAllowOneRedoAgainInANewJob() throws Exception {
    // given: the previous job used the redo of the index
    restore(DATED);
    TestFences.acquired(client, JOB).write(doc -> doc.withRedoOf(DATED));
    final var blockCalls = new AtomicInteger();
    final var writingTransport =
        new HookedTransport(
            client._transport(),
            "es/indices.put_settings",
            request -> {
              // the first block of the temp copy takes a write, the second one does not
              if (blockCalls.incrementAndGet() == 2) {
                client.index(i -> i.index(DATED).document(Map.of("a", "2")));
              }
            });
    final var retrier = new Retrier();
    final var newJob = TestFences.acquired(client, "next-job");
    final var copyClient = new ElasticsearchClient(writingTransport);
    final var copier =
        new IndexCopier(
            new IndexOperations(copyClient, retrier, settings(Map.of())),
            new ClusterInspector(copyClient, retrier),
            new IndexDeleter(copyClient, retrier, newJob),
            newJob);

    // when
    final var copied = copier.copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(newJob.state().redo()).containsEntry(DATED, 1);
  }

  @Test
  void shouldDeleteNothingWhenAnotherJobTakesOverBeforeTheSourceIsDeleted() throws Exception {
    // given: the state document is taken over when the temp copy is marked as swap started, the
    // last step before the source is deleted
    restore(DATED);
    final var markerWrites = new AtomicInteger();
    final var takingOver =
        new HookedTransport(
            client._transport(),
            "es/indices.put_mapping",
            request -> {
              if (markerWrites.incrementAndGet() == 2) {
                TestFences.acquired(client, "other-job");
              }
            });

    // when
    final var copy =
        (ThrowingCallable) () -> copier(new ElasticsearchClient(takingOver)).copy(DATED);

    // then
    assertThatThrownBy(copy)
        .isInstanceOfSatisfying(
            SupersededException.class, e -> assertThat(e.sameJobOrMissing()).isFalse());
    assertThat(createdVersion(state(DATED))).isLessThan(FIRST_ES8_VERSION);
    assertThat(indexExists(TmpCopy.tmpName(DATED))).isTrue();
  }

  @Test
  void shouldLeaveTheMarkerAloneWhenAnotherJobTakesOverBeforeTheCopyIsMarkedComplete()
      throws Exception {
    // given: the state document is taken over once the temp copy is green, right before the marker
    // says that the copy is complete
    restore(DATED);
    final var tmp = TmpCopy.tmpName(DATED);
    final var takingOver =
        new HookedTransport(
            client._transport(),
            "es/cluster.health",
            request -> {
              if (((HealthRequest) request).index().contains(tmp)) {
                TestFences.acquired(client, "other-job");
              }
            });

    // when
    final var copy =
        (ThrowingCallable) () -> copier(new ElasticsearchClient(takingOver)).copy(DATED);

    // then: a late write of the old pod would set the progress behind the pod that took over
    assertThatThrownBy(copy).isInstanceOf(SupersededException.class);
    final var marker =
        JSON.readTree(
            client
                .indices()
                .getMapping(g -> g.index(tmp))
                .get(tmp)
                .mappings()
                .meta()
                .get(TmpCopy.Marker.KEY)
                .toJson()
                .toString());
    assertThat(marker.get(TmpCopy.Marker.COPY_COMPLETE).asBoolean()).isFalse();
  }

  @Test
  void shouldDeleteNothingWhenAPodOfTheSameJobTakesOverBeforeTheTempCopyIsDeleted()
      throws Exception {
    // given: the state document is taken over once the clone is green, right before the temp copy
    // is deleted
    restore(DATED);
    final var tmp = TmpCopy.tmpName(DATED);
    final var takingOver =
        new HookedTransport(
            client._transport(),
            "es/cluster.health",
            request -> {
              final var indices = ((HealthRequest) request).index();
              if (indices.contains(DATED) && !indices.contains(tmp)) {
                TestFences.acquired(client, JOB);
              }
            });

    // when
    final var copy =
        (ThrowingCallable) () -> copier(new ElasticsearchClient(takingOver)).copy(DATED);

    // then: the clone is done, and the temp copy is left for the pod that took over
    assertThatThrownBy(copy)
        .isInstanceOfSatisfying(
            SupersededException.class, e -> assertThat(e.sameJobOrMissing()).isTrue());
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(indexExists(tmp)).isTrue();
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
    final var tmp = TmpCopy.tmpName(DATED);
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
    final var waitingClient = new ElasticsearchClient(waitingTransport);
    // a slice of one second, so that the wait that runs out does not take the 20 seconds of a run
    final var copied =
        copier(waitingClient, Map.of(MigratorSettings.WAIT_SLICE_VARIABLE, "1s")).copy(DATED);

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
    final var tmp = TmpCopy.tmpName(DATED);
    final var writes = new ArrayList<MarkerWrite>();
    final var creations = new ArrayList<JsonNode>();
    final var spyingTransport =
        new HookedTransport(
            new HookedTransport(
                client._transport(),
                "es/indices.create",
                request ->
                    creations.add(
                        JSON.readTree(
                            ((CreateIndexRequest) request)
                                .mappings()
                                .meta()
                                .get(TmpCopy.Marker.KEY)
                                .toJson()
                                .toString()))),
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

    // then: the temp copy is created with its marker and marked twice more, and the marker is
    // gone from the source at the end
    assertThat(copied).isTrue();
    assertThat(creations).hasSize(1);
    assertThat(writes).hasSize(3);
    assertThat(writes.stream().map(MarkerWrite::index)).containsExactly(tmp, tmp, DATED);
    final var created = creations.get(0);
    final var copyComplete = writes.get(0).marker();
    final var swapStarted = writes.get(1).marker();
    assertThat(writes.get(2).marker()).isNull();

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

  @Test
  void shouldHoldAndKeepTheCopyWhenTheSourceIsMissingAndTheSwapNeverStarted() throws Exception {
    // given: the pod died after the copy was complete, and someone deleted the source meanwhile
    restore(DATED);
    final var dying = crashBefore("es/indices.put_settings", 2);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    http("DELETE", elasticsearchUrl() + "/" + DATED, null);

    // when
    final var copy = (ThrowingCallable) () -> copier().copy(DATED);

    // then
    assertThatThrownBy(copy)
        .isInstanceOfSatisfying(
            HoldException.class,
            e -> assertThat(e.reason()).startsWith(ReasonCode.UNRECOVERABLE_SWAP.code()));
    assertThat(TestFences.acquired(client, JOB).state().hold())
        .startsWith(ReasonCode.UNRECOVERABLE_SWAP.code());
    assertThat(indexExists(DATED)).isFalse();
    assertThat(indexExists(TmpCopy.tmpName(DATED))).isTrue();
  }

  @Test
  void shouldContinueAtTheWriteBlockWhenThePodDiedAfterTheCopyWasComplete() throws Exception {
    // given: the pod died after the replicas, before the write block
    addIlmBlockAndAlias();
    final var dying = crashBefore("es/indices.put_settings", 2);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    final var counters = new Counters();
    final var restarted = countingClient(counters);

    // when
    final var copied = copier(restarted).copy(DATED);

    // then: it neither created the copy again nor reindexed
    assertThat(copied).isTrue();
    assertThat(counters.creates).hasValue(0);
    assertThat(counters.reindexStarts).hasValue(0);
    assertThat(counters.clones).hasValue(1);
    assertThat(counters.settingChanges).hasValue(1);
    final var after = state(DATED);
    assertThat(createdVersion(after)).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(after.aliases()).containsOnlyKeys(ALIAS);
    assertThat(after.settings().index().lifecycle().name()).isEqualTo(POLICY);
    assertThat(after.mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldCopyAgainWhenTheSourceChangedAfterTheCopyWasComplete() throws Exception {
    // given: the pod died after the copy was complete, and the source took a write meanwhile
    restore(DATED);
    final var dying = crashBefore("es/indices.put_settings", 2);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    indexMoreDocuments(1);

    // when
    final var copied = copier().copy(DATED);

    // then: nothing the write added is lost
    assertThat(copied).isTrue();
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(2);
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldFinishTheSwapWhenThePodDiedBeforeDeletingTheUnchangedSource() throws Exception {
    // given: the pod died after it wrote swap_started, before it deleted the source
    addIlmBlockAndAlias();
    final var dying = crashBefore("es/indices.delete", 1, DATED);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    final var counters = new Counters();
    final var restarted = countingClient(counters);

    // when
    final var copied = copier(restarted).copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(counters.creates).hasValue(0);
    assertThat(counters.reindexStarts).hasValue(0);
    assertThat(counters.clones).hasValue(1);
    assertThat(counters.settingChanges).hasValue(0);
    final var after = state(DATED);
    assertThat(createdVersion(after)).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(after.aliases()).containsOnlyKeys(ALIAS);
    assertThat(after.mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldHoldAndKeepBothWhenTheSourceChangedAfterTheSwapStarted() throws Exception {
    // given: the pod died before it deleted the source, which took a write meanwhile
    restore(DATED);
    final var dying = crashBefore("es/indices.delete", 1, DATED);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    indexMoreDocuments(1);

    // when
    final var copy = (ThrowingCallable) () -> copier().copy(DATED);

    // then
    assertThatThrownBy(copy)
        .isInstanceOfSatisfying(
            HoldException.class,
            e -> assertThat(e.reason()).startsWith(ReasonCode.SWAP_CONFLICT.code()));
    assertThat(TestFences.acquired(client, JOB).state().hold())
        .startsWith(ReasonCode.SWAP_CONFLICT.code());
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(2);
    assertThat(indexExists(TmpCopy.tmpName(DATED))).isTrue();
  }

  @Test
  void shouldCopyAgainWhenTheMarkerOfACompleteCopyLacksWhatTheCloneNeeds() throws Exception {
    // given: the pod died after the copy was complete, and its marker lost the clone spec
    restore(DATED);
    final var dying = crashBefore("es/indices.put_settings", 2);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    dropTheCloneSpecFromTheMarker();
    final var counters = new Counters();
    final var restarted = countingClient(counters);

    // when
    final var copied = copier(restarted).copy(DATED);

    // then: the source is still there, so the copy was deleted and made again from it
    assertThat(copied).isTrue();
    assertThat(counters.creates).hasValue(1);
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldHoldAndKeepBothWhenTheMarkerOfAStartedSwapLacksWhatTheCloneNeeds() throws Exception {
    // given: the pod died before it deleted the source, and the marker lost the clone spec
    restore(DATED);
    final var dying = crashBefore("es/indices.delete", 1, DATED);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    dropTheCloneSpecFromTheMarker();

    // when
    final var copy = (ThrowingCallable) () -> copier().copy(DATED);

    // then: a clone could not restore the aliases, blocks and ILM settings, so a human decides
    assertThatThrownBy(copy)
        .isInstanceOfSatisfying(
            HoldException.class,
            e -> assertThat(e.reason()).startsWith(ReasonCode.UNRECOVERABLE_SWAP.code()));
    assertThat(TestFences.acquired(client, JOB).state().hold())
        .startsWith(ReasonCode.UNRECOVERABLE_SWAP.code());
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(indexExists(TmpCopy.tmpName(DATED))).isTrue();
  }

  /** Leaves the marker of the temporary copy as an older or damaged one would be: no clone spec. */
  private static void dropTheCloneSpecFromTheMarker() throws Exception {
    final var tmp = TmpCopy.tmpName(DATED);
    final var marker =
        (ObjectNode)
            JSON.readTree(state(tmp).mappings().meta().get(TmpCopy.Marker.KEY).toJson().toString());
    marker.remove(
        List.of(
            TmpCopy.Marker.DOC_COUNT,
            TmpCopy.Marker.ALIASES,
            TmpCopy.Marker.BLOCKS,
            TmpCopy.Marker.LIFECYCLE));
    http(
        "PUT",
        elasticsearchUrl() + "/" + tmp + "/_mapping",
        JSON.writeValueAsString(Map.of("_meta", Map.of(TmpCopy.Marker.KEY, marker))));
  }

  /** A client of a restarted pod that counts the requests that would redo a step. */
  private static ElasticsearchClient countingClient(final Counters counters) {
    return new ElasticsearchClient(countingTransport(counters));
  }

  private static ElasticsearchTransport countingTransport(final Counters counters) {
    final var reindexes =
        new HookedTransport(
            client._transport(), "es/reindex", request -> counters.reindexStarts.incrementAndGet());
    final var creates =
        new HookedTransport(
            reindexes, "es/indices.create", request -> counters.creates.incrementAndGet());
    final var settings =
        new HookedTransport(
            creates,
            "es/indices.put_settings",
            request -> counters.settingChanges.incrementAndGet());
    return new HookedTransport(
        settings, "es/indices.clone", request -> counters.clones.incrementAndGet());
  }

  @Test
  void shouldCloneTheSourceFromTheCopyWhenThePodDiedAfterDeletingTheSource() throws Exception {
    // given: the pod died after it deleted the source, before it cloned the copy
    addIlmBlockAndAlias();
    final var dying = crashBefore("es/indices.clone", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    assertThat(indexExists(DATED)).isFalse();
    final var counters = new Counters();
    final var restarted = countingClient(counters);

    // when
    final var copied = copier(restarted).copy(DATED);

    // then: the source is back as it was, from the copy alone
    assertThat(copied).isTrue();
    assertThat(counters.creates).hasValue(0);
    assertThat(counters.reindexStarts).hasValue(0);
    assertThat(counters.clones).hasValue(1);
    final var after = state(DATED);
    assertThat(createdVersion(after)).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(after.aliases()).containsOnlyKeys(ALIAS);
    assertThat(after.aliases().get(ALIAS).indexRouting()).isEqualTo("r1");
    assertThat(after.settings().index().blocks().readOnlyAllowDelete()).isTrue();
    assertThat(after.settings().index().blocks().write()).isNotEqualTo(true);
    assertThat(after.settings().index().lifecycle().name()).isEqualTo(POLICY);
    assertThat(after.mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldDeleteTheCopyWhenThePodDiedAfterTheClone() throws Exception {
    // given: the pod died after it cloned the copy, before it deleted it
    restore(DATED);
    // crash before the 2nd health wait: the 1st is the copy after its replicas, the 2nd is the
    // source after the clone
    final var dying = crashBefore("es/cluster.health", 2);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    assertThat(existing()).containsExactlyInAnyOrder(DATED, TmpCopy.tmpName(DATED));
    // only a finished clone puts the marker on the source
    assertThat(state(DATED).mappings().meta()).containsKey("es9_migration");
    final var counters = new Counters();
    final var restarted = countingClient(counters);

    // when
    final var copied = copier(restarted).copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(counters.creates).hasValue(0);
    assertThat(counters.reindexStarts).hasValue(0);
    assertThat(counters.clones).hasValue(0);
    assertThat(state(DATED).mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldWaitForAHalfClonedSourceInsteadOfHoldingOrCloningAgain() throws Exception {
    // given: the pod died while the clone was not allocated yet, so that the source is red
    restore(DATED);
    final var dying = crashBefore("es/indices.clone", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    final var url = elasticsearchUrl();
    cloneTheCopyToANodeThatDoesNotExist();
    final var counters = new Counters();
    final var restarted =
        new ElasticsearchClient(
            new HookedTransport(
                countingTransport(counters),
                "es/cluster.health",
                request -> allocateAgain(url + "/" + DATED + "/_settings")));

    // when
    final var copied = copier(restarted).copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(counters.clones).hasValue(0);
    assertThat(counters.creates).hasValue(0);
    assertThat(TestFences.acquired(client, JOB).state().hold()).isNull();
    assertThat(state(DATED).mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldFailTheJobWithoutHoldingWhenTheSourceStaysRed() throws Exception {
    // given: the pod died while the clone was not allocated, and nothing allocates it again
    restore(DATED);
    final var dying = crashBefore("es/indices.clone", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    cloneTheCopyToANodeThatDoesNotExist();
    final var impatient =
        copier(
            client,
            Map.of(
                MigratorSettings.WAIT_SLICE_VARIABLE,
                "200ms",
                MigratorSettings.GREEN_TIMEOUT_VARIABLE,
                "500ms"));

    // when
    final var copy = (ThrowingCallable) () -> impatient.copy(DATED);

    // then: the Job fails and the retry waits again, a HOLD would outlive the Job
    assertThatThrownBy(copy)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("is not green");
    assertThat(TestFences.acquired(client, JOB).state().hold()).isNull();
    assertThat(indexExists(TmpCopy.tmpName(DATED))).isTrue();
    assertThat(indexExists(DATED)).isTrue();
  }

  @Test
  void shouldWaitForTheCopyToBeGreenBeforeItDeletesTheSource() throws Exception {
    // given: the pod died after the copy was complete, and the copy lost its replicas since then
    restore(DATED);
    final var tmp = TmpCopy.tmpName(DATED);
    final var dying = crashBefore("es/indices.put_settings", 2);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    setReplicas(tmp, 1);
    final var copyWhenTheSourceIsDeleted = new AtomicReference<HealthStatus>();
    final var restarted =
        new ElasticsearchClient(
            new HookedTransport(
                new HookedTransport(
                    client._transport(),
                    "es/indices.delete",
                    request -> recordHealthOnce(copyWhenTheSourceIsDeleted, tmp)),
                "es/cluster.health",
                request -> setReplicas(tmp, 0)));

    // when
    final var copied = copier(restarted, QUICKLY_NOT_GREEN).copy(DATED);

    // then: the source was deleted only once the copy had its replicas again
    assertThat(copied).isTrue();
    assertThat(copyWhenTheSourceIsDeleted).hasValue(HealthStatus.Green);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldWaitForARedSourceInsteadOfHoldingWhenTheSwapAlreadyStarted() throws Exception {
    // given: the pod died before it deleted the source, which is red now because a node restarted
    final var tmp = TmpCopy.tmpName(DATED);
    final var url = elasticsearchUrl();
    swapStartedAndSourceRed();
    // the same outage took the replicas of the copy: the source is allocated again during the
    // first wait, and the copy during the second
    final var waits = new AtomicInteger();
    final var copyWhenTheSourceIsDeleted = new AtomicReference<HealthStatus>();
    final var restarted =
        new ElasticsearchClient(
            new HookedTransport(
                new HookedTransport(
                    client._transport(),
                    "es/indices.delete",
                    request -> recordHealthOnce(copyWhenTheSourceIsDeleted, tmp)),
                "es/cluster.health",
                request -> {
                  if (waits.getAndIncrement() == 0) {
                    allocateAgain(url + "/" + DATED + "/_settings");
                    setReplicas(tmp, 1);
                  } else {
                    setReplicas(tmp, 0);
                  }
                }));

    // when
    final var copied = copier(restarted, QUICKLY_NOT_GREEN).copy(DATED);

    // then: it waited for the source and decided again, instead of setting a HOLD that outlives
    // the Job, and it waited for the copy again before it deleted the source
    assertThat(copied).isTrue();
    assertThat(TestFences.acquired(client, JOB).state().hold()).isNull();
    assertThat(copyWhenTheSourceIsDeleted).hasValue(HealthStatus.Green);
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldReadTheStateAgainWhenTheSourceRecoversBeforeItDecidesToHold() throws Exception {
    // given: the swap started and the source is red when the state is read, but it has recovered
    // when the pod looks at it again, so that the unreadable source was read as a changed one
    swapStartedAndSourceRed();
    final var url = elasticsearchUrl();
    final var catCalls = new AtomicInteger();
    final var restarted =
        new ElasticsearchClient(
            new HookedTransport(
                client._transport(),
                "es/cat.indices",
                request -> {
                  // the 1st call reads the source with the state, the 2nd asks whether it is red
                  if (catCalls.incrementAndGet() == 2) {
                    allocateAgain(url + "/" + DATED + "/_settings");
                    client.cluster().health(h -> h.index(DATED).waitForStatus(HealthStatus.Yellow));
                  }
                }));

    // when
    final var copied = copier(restarted, QUICKLY_NOT_GREEN).copy(DATED);

    // then: no HOLD, which outlives the Job, and the swap went on from the source it found
    assertThat(copied).isTrue();
    assertThat(TestFences.acquired(client, JOB).state().hold()).isNull();
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  /** The pod died before it deleted the source, and the source is red since a node restarted. */
  private void swapStartedAndSourceRed() throws Exception {
    restore(DATED);
    final var dying = crashBefore("es/indices.delete", 1, DATED);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    final var url = elasticsearchUrl();
    // opening an index that no node may hold leaves its primaries unassigned, with the data on disk
    http("POST", url + "/" + DATED + "/_close", null);
    putSettings(
        url + "/" + DATED + "/_settings",
        "{\"index.routing.allocation.require._name\":\"nowhere\"}");
    http("POST", url + "/" + DATED + "/_open?wait_for_active_shards=0&timeout=1s", null);
  }

  private static void setReplicas(final String index, final int replicas) throws IOException {
    putSettings(
        elasticsearchUrl() + "/" + index + "/_settings",
        "{\"index.number_of_replicas\":" + replicas + "}");
  }

  private static void recordHealthOnce(
      final AtomicReference<HealthStatus> health, final String index) throws IOException {
    health.compareAndSet(null, client.cluster().health(h -> h.index(index)).status());
  }

  /** The source is then a half-done clone: it exists, and it is red until it is allocated again. */
  private static void cloneTheCopyToANodeThatDoesNotExist() throws Exception {
    http(
        "POST",
        elasticsearchUrl() + "/" + TmpCopy.tmpName(DATED) + "/_clone/" + DATED + "?timeout=1s",
        """
        {"settings":{"index.number_of_replicas":0,"index.routing.allocation.require._name":"nowhere","index.blocks.write":false}}\
        """);
  }

  private static void allocateAgain(final String settingsUrl) throws IOException {
    putSettings(settingsUrl, "{\"index.routing.allocation.require._name\":null}");
  }

  private static void putSettings(final String settingsUrl, final String settings)
      throws IOException {
    try {
      http("PUT", settingsUrl, settings);
    } catch (final IOException e) {
      throw e;
    } catch (final Exception e) {
      throw new IOException(e);
    }
  }

  @Test
  void shouldReplaceAnEmptyIndexThatTookTheSourcesPlaceWithTheClone() throws Exception {
    // given: the source is gone and something created an empty index under its name meanwhile
    restore(DATED);
    final var dying = crashBefore("es/indices.clone", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    http("PUT", elasticsearchUrl() + "/" + DATED, "{}");
    final var counters = new Counters();
    final var restarted = countingClient(counters);

    // when
    final var copied = copier(restarted).copy(DATED);

    // then: the document of the source is back, from the copy
    assertThat(copied).isTrue();
    assertThat(counters.clones).hasValue(1);
    assertThat(counters.creates).hasValue(0);
    assertThat(counters.reindexStarts).hasValue(0);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(state(DATED).mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldHoldAndKeepBothWhenANewIndexWithDocumentsTookTheSourcesPlace() throws Exception {
    // given: the source is gone and an index with documents of its own took its name
    restore(DATED);
    final var dying = crashBefore("es/indices.clone", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    http("PUT", elasticsearchUrl() + "/" + DATED, "{}");
    client.index(d -> d.index(DATED).id("new").document(Map.of("a", "new")));
    client.indices().refresh(r -> r.index(DATED));

    // when
    final var copy = (ThrowingCallable) () -> copier().copy(DATED);

    // then: neither side is touched
    assertThatThrownBy(copy)
        .isInstanceOfSatisfying(
            HoldException.class,
            e -> assertThat(e.reason()).startsWith(ReasonCode.FRESH_NONEMPTY_INDEX.code()));
    assertThat(TestFences.acquired(client, JOB).state().hold())
        .startsWith(ReasonCode.FRESH_NONEMPTY_INDEX.code());
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(indexExists(TmpCopy.tmpName(DATED))).isTrue();
  }

  @Test
  void shouldNotRedoAnIndexThatAnEarlierPodFinished() throws Exception {
    // given: the index was copied, and the pod died before it reported it
    restore(DATED);
    assertThat(copier().copy(DATED)).isTrue();
    final var counters = new Counters();
    final var restarted = countingClient(counters);

    // when
    final var copied = copier(restarted).copy(DATED);

    // then: it sent nothing that creates, reindexes, clones or changes the index
    assertThat(copied).isTrue();
    assertThat(counters.creates).hasValue(0);
    assertThat(counters.reindexStarts).hasValue(0);
    assertThat(counters.clones).hasValue(0);
    assertThat(counters.settingChanges).hasValue(0);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldGetTheSourceBackFromTheCopyWhenTheJobRestartsAfterItWasDeleted() throws Exception {
    // given: the pod died after it deleted the source, before it cloned the copy
    addIlmBlockAndAlias();
    final var dying = crashBefore("es/indices.clone", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    assertThat(indexExists(DATED)).isFalse();

    // when: the next pod runs the whole Job, not only the copy
    final var result = executor().run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    final var after = state(DATED);
    assertThat(createdVersion(after)).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(after.aliases()).containsOnlyKeys(ALIAS);
    assertThat(after.mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldKeepTheSourceAndFinishWhenTheJobRestartsAfterTheCopyWasComplete() throws Exception {
    // given: the pod died after the replicas, before the write block
    restore(DATED);
    final var dying = crashBefore("es/indices.put_settings", 2);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    final var copy = state(TmpCopy.tmpName(DATED));
    final var marker = copy.mappings().meta().get(TmpCopy.Marker.KEY).toJson().asJsonObject();
    assertThat(marker.getBoolean(TmpCopy.Marker.COPY_COMPLETE)).isTrue();
    assertThat(marker.getBoolean(TmpCopy.Marker.SWAP_STARTED)).isFalse();
    // a copy that was never blocked has no block settings at all
    assertThat(copy.settings().index().blocks())
        .satisfiesAnyOf(
            blocks -> assertThat(blocks).isNull(),
            blocks -> assertThat(blocks.write()).isNotEqualTo(true));

    // when: the cleanup of the Job runs first and must leave the source and its copy alone
    final var result = executor().run(Group.OC);

    // then
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(1);
    assertThat(existing()).containsExactly(DATED);
  }

  private static MigrateExecutor executor() throws IOException {
    final var retrier = new Retrier();
    final var fence = TestFences.acquired(client, JOB);
    final var inspector = new ClusterInspector(client, retrier);
    final var deleter = new IndexDeleter(client, retrier, fence);
    return new MigrateExecutor(
        inspector,
        deleter,
        new IndexClassifier(),
        new IndexCopier(
            new IndexOperations(client, retrier, settings(Map.of())), inspector, deleter, fence),
        fence,
        new Quiescence(inspector, settings(Map.of())),
        new IlmControl(client, retrier, settings(Map.of())),
        new SystemFeatureMigrator(client, retrier, settings(Map.of())));
  }

  @Test
  void shouldHoldWhenADocumentOfANewIndexIsNotRefreshedYet() throws Exception {
    // given: an index took the source's name and holds an acknowledged document that no refresh
    // has made searchable
    restore(DATED);
    final var dying = crashBefore("es/indices.clone", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    http(
        "PUT",
        elasticsearchUrl() + "/" + DATED,
        "{\"settings\":{\"index.refresh_interval\":\"-1\"}}");
    client.index(d -> d.index(DATED).id("new").document(Map.of("a", "new")));

    // when
    final var copy = (ThrowingCallable) () -> copier().copy(DATED);

    // then: it is not taken for empty, so it is neither deleted nor replaced
    assertThatThrownBy(copy)
        .isInstanceOfSatisfying(
            HoldException.class,
            e -> assertThat(e.reason()).startsWith(ReasonCode.FRESH_NONEMPTY_INDEX.code()));
    assertThat(client.get(g -> g.index(DATED).id("new"), Map.class).found()).isTrue();
    assertThat(indexExists(TmpCopy.tmpName(DATED))).isTrue();
  }

  @Test
  void shouldOnlyStripTheMarkerWhenTheCloneIsDoneAndTheCopyIsGone() throws Exception {
    // given: the pod died when it was about to delete the copy, which is gone by now
    restore(DATED);
    final var dying = crashBefore("es/indices.delete", 1, TmpCopy.tmpName(DATED));
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    http("DELETE", elasticsearchUrl() + "/" + TmpCopy.tmpName(DATED), null);
    assertThat(state(DATED).mappings().meta()).containsKey("es9_migration");

    // when
    final var copied = copier().copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(state(DATED).mappings().meta()).doesNotContainKey("es9_migration");
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldDeleteACopyWithoutMarkerAndCopyTheIndexFromTheStart() throws Exception {
    // given: a copy that something else made
    restore(DATED);
    http("PUT", elasticsearchUrl() + "/" + TmpCopy.tmpName(DATED), "{}");

    // when
    final var copied = copier().copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldReattachToTheReindexOfADeadPodInsteadOfStartingItAgain() throws Exception {
    // given: a pod died after it created the temporary copy, and its reindex runs on, slowly
    restore(DATED);
    indexMoreDocuments(19);
    final var dying = crashBefore("es/reindex", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    final var taskId = startReindexIntoTheCopy(false, null);
    final var reindexStarts = new AtomicInteger();
    final var taskPolls = new AtomicInteger();
    final var restarted =
        new ElasticsearchClient(
            new HookedTransport(
                new HookedTransport(
                    client._transport(), "es/reindex", request -> reindexStarts.incrementAndGet()),
                "es/tasks.get",
                request -> {
                  taskPolls.incrementAndGet();
                  speedUp(taskId);
                }));

    // when
    final var copied = copier(restarted).copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(reindexStarts).hasValue(0);
    assertThat(taskPolls.get()).isPositive();
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(20);
    assertThat(existing()).containsExactly(DATED);
  }

  @Test
  void shouldNotReindexAgainWhenTheCopyAlreadyHoldsEveryDocument() throws Exception {
    // given: the reindex of the dead pod finished before the new pod looked
    restore(DATED);
    indexMoreDocuments(19);
    final var dying = crashBefore("es/reindex", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    awaitDone(startReindexIntoTheCopy(true, null));
    final var reindexStarts = new AtomicInteger();
    final var taskPolls = new AtomicInteger();
    final var restarted =
        new ElasticsearchClient(
            new HookedTransport(
                new HookedTransport(
                    client._transport(), "es/reindex", request -> reindexStarts.incrementAndGet()),
                "es/tasks.get",
                request -> taskPolls.incrementAndGet()));

    // when
    final var copied = copier(restarted).copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(reindexStarts).hasValue(0);
    assertThat(taskPolls).hasValue(0);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(20);
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
  }

  @Test
  void shouldReindexTheMissingDocumentsIntoTheSameCopyWhenTheTaskIsGone() throws Exception {
    // given: the reindex of the dead pod ended after half of the documents
    restore(DATED);
    indexMoreDocuments(19);
    final var dying = crashBefore("es/reindex", 1);
    assertThatThrownBy(() -> copier(dying).copy(DATED)).isInstanceOf(Crash.class);
    awaitDone(startReindexIntoTheCopy(true, 10L));
    final var reindexStarts = new AtomicInteger();
    final var restarted =
        new ElasticsearchClient(
            new HookedTransport(
                client._transport(), "es/reindex", request -> reindexStarts.incrementAndGet()));

    // when
    final var copied = copier(restarted).copy(DATED);

    // then
    assertThat(copied).isTrue();
    assertThat(reindexStarts).hasValue(1);
    assertThat(client.count(c -> c.index(DATED)).count()).isEqualTo(20);
    assertThat(createdVersion(state(DATED))).isGreaterThanOrEqualTo(FIRST_ES8_VERSION);
    assertThat(existing()).containsExactly(DATED);
  }

  private static void indexMoreDocuments(final int count) throws Exception {
    for (int i = 0; i < count; i++) {
      final var id = i;
      client.index(d -> d.index(DATED).id("extra-" + id).document(Map.of("a", "e" + id)));
    }
    client.indices().refresh(r -> r.index(DATED));
  }

  /**
   * Starts the reindex that the dead pod would have started, with its task id, so that it runs when
   * the new pod looks for it.
   *
   * @param fast run it unthrottled instead of one document a second
   * @param maxDocs stop it after this many documents, or {@code null} to copy them all
   */
  private static String startReindexIntoTheCopy(final boolean fast, final Long maxDocs)
      throws Exception {
    final var opaque =
        client._transportOptions().toBuilder()
            .setHeader("X-Opaque-Id", "es9-migration-" + DATED)
            .build();
    return client
        .withTransportOptions(opaque)
        .reindex(
            r ->
                r.source(s -> s.index(DATED).size(1))
                    .dest(d -> d.index(TmpCopy.tmpName(DATED)))
                    .slices(Slices.of(sl -> sl.computed(SlicesCalculation.Auto)))
                    .requestsPerSecond(fast ? -1f : 1f)
                    .maxDocs(maxDocs)
                    .waitForCompletion(false))
        .task();
  }

  private static void speedUp(final String taskId) throws IOException {
    client.reindexRethrottle(r -> r.taskId(taskId).requestsPerSecond(-1f));
  }

  private static void awaitDone(final String taskId) {
    Awaitility.await()
        .atMost(Duration.ofMinutes(1))
        .untilAsserted(
            () -> assertThat(client.tasks().get(g -> g.taskId(taskId)).completed()).isTrue());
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

  private static IndexCopier copier() throws IOException {
    return copier(client);
  }

  private static IndexCopier copier(final ElasticsearchClient copyClient) throws IOException {
    return copier(copyClient, Map.of());
  }

  private static IndexCopier copier(
      final ElasticsearchClient copyClient, final Map<String, Object> settings) throws IOException {
    final var retrier = new Retrier();
    final var fence = TestFences.acquired(client, JOB);
    return new IndexCopier(
        new IndexOperations(copyClient, retrier, settings(settings)),
        new ClusterInspector(copyClient, retrier),
        new IndexDeleter(copyClient, retrier, fence),
        fence);
  }

  private static boolean indexExists(final String index) throws IOException {
    return client.indices().exists(e -> e.index(index)).value();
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
        .filter(n -> !n.startsWith(".") && !n.equals(StateStore.INDEX))
        .toList();
  }

  /**
   * A client that stops the pod before the n-th request to the endpoint that names the index, as a
   * pod that dies there.
   */
  private ElasticsearchClient crashBefore(
      final String endpointId, final int nth, final String... indexNames) {
    final var calls = new AtomicInteger();
    final var dying =
        new ElasticsearchClient(
            new HookedTransport(
                client._transport(),
                endpointId,
                request -> {
                  final var matches =
                      indexNames.length == 0
                          || (request instanceof final DeleteIndexRequest delete
                              && delete.index().containsAll(List.of(indexNames)));
                  if (matches && calls.incrementAndGet() == nth) {
                    throw new Crash();
                  }
                }));
    dyingPods.add(dying);
    return dying;
  }

  /** What a restarted pod sent that tells how far it had to go again. */
  private record Counters(
      AtomicInteger creates,
      AtomicInteger reindexStarts,
      AtomicInteger settingChanges,
      AtomicInteger clones) {
    Counters() {
      this(new AtomicInteger(), new AtomicInteger(), new AtomicInteger(), new AtomicInteger());
    }
  }

  /** What the pod's death looks like to the code under test: nothing catches it. */
  private static final class Crash extends RuntimeException {}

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

    /** Owns nothing: the shared client closes the connection, so closing a wrapper is safe. */
    @Override
    public void close() {}
  }

  @FunctionalInterface
  private interface IoAction {
    void run(Object request) throws IOException;
  }
}
