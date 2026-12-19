/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch._types.ExpandWildcard;
import co.elastic.clients.elasticsearch._types.LifecycleOperationMode;
import co.elastic.clients.elasticsearch.indices.DataStream;
import co.elastic.clients.elasticsearch.migration.get_feature_upgrade_status.MigrationStatus;
import io.camunda.migration.es9.Es7MigratedClusterIT;
import io.camunda.migration.es9.classify.IndexClassifier;
import io.camunda.migration.es9.command.ModeResult;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.Fence;
import io.camunda.migration.es9.es.IlmControl;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.IndexOperations;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.es.StateStore;
import io.camunda.migration.es9.es.SystemFeatureMigrator;
import io.camunda.migration.es9.es.TestFences;
import io.camunda.migration.es9.model.Group;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs {@code migrate} for a whole group against pre-8 indices that came from Elasticsearch 7. */
final class Es9MigrateRunIT extends Es7MigratedClusterIT {

  private static final String LISTED = "operate-user-1.2.0_";
  private static final String COPIED_OC = "zeebe-record-job_8.2.0_2023-01-01";
  private static final String EMPTY_PROCESS_INSTANCE = "optimize-process-instance-empty_v8";
  private static final String FULL_PROCESS_INSTANCE = "optimize-process-instance-full_v8";
  private static final String SYSTEM_INDEX = ".tasks";
  private static final String ILM_STREAM = "ilm-history-5";
  private static final String UNKNOWN_STREAM = "unknown-stream";

  private static final List<String> STREAMS = List.of(ILM_STREAM, UNKNOWN_STREAM);

  /** Fixture index to its document, or null for an empty index. */
  private static final Map<String, String> FIXTURES =
      Map.of(
          LISTED, "{\"a\":1}",
          COPIED_OC, "{\"a\":1}",
          EMPTY_PROCESS_INSTANCE, "",
          FULL_PROCESS_INSTANCE, "{\"a\":1}",
          SYSTEM_INDEX, "{}");

  @BeforeAll
  static void createPre8IndicesOnEs7ThenStartEs8(@TempDir final Path repository) throws Exception {
    start(new Fixtures(FIXTURES, STREAMS, "*," + SYSTEM_INDEX), repository);
  }

  @AfterEach
  void removeEverythingTheTestAdded() throws Exception {
    final var url = elasticsearchUrl();
    for (final var stream : STREAMS) {
      http("DELETE", url + "/_data_stream/" + stream, null, 404);
    }
    http(
        "DELETE",
        url + "/" + String.join(",", FIXTURES.keySet()) + "?ignore_unavailable=true",
        null);
    http("DELETE", url + "/" + StateStore.INDEX + "?ignore_unavailable=true", null);
  }

  @Test
  void shouldRewriteTheOcGroupLeaveIlmRunningAndDeleteTheStateDocument() throws Exception {
    // given
    restore(LISTED, COPIED_OC);

    // when
    final var result = executor().run(Group.OC);

    // then: the listed index is deleted, the other one rewritten as an ES 8 index
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(existing()).containsExactly(COPIED_OC);
    assertThat(client.count(c -> c.index(COPIED_OC)).count()).isEqualTo(1);
    assertThat(client.ilm().getStatus().operationMode()).isEqualTo(LifecycleOperationMode.Running);
    assertThat(stateDocumentExists()).isFalse();
  }

  @Test
  void shouldRewriteTheOptimizeGroupMigrateItsSystemIndexAndDeleteTheStateDocument()
      throws Exception {
    // given
    restore(EMPTY_PROCESS_INSTANCE, FULL_PROCESS_INSTANCE, SYSTEM_INDEX, ILM_STREAM);
    assertThat(client.migration().getFeatureUpgradeStatus().migrationStatus())
        .isEqualTo(MigrationStatus.MigrationNeeded);

    // when
    final var result = executor().run(Group.OPTIMIZE);

    // then: the empty index and the old stream are deleted, the full index is rewritten
    assertThat(result).isInstanceOf(ModeResult.Done.class);
    assertThat(existing()).containsExactly(FULL_PROCESS_INSTANCE);
    assertThat(streams()).isEmpty();
    assertThat(client.migration().getFeatureUpgradeStatus().migrationStatus())
        .isEqualTo(MigrationStatus.NoMigrationNeeded);
    assertThat(stateDocumentExists()).isFalse();
  }

  @Test
  void shouldNeedAnUncleanHumanWhenAnUnknownStreamHasAPre8BackingIndex() throws Exception {
    // given
    restore(ILM_STREAM, UNKNOWN_STREAM);

    // when
    final var result = executor().run(Group.OPTIMIZE);

    // then
    assertThat(result)
        .isEqualTo(
            new ModeResult.NeedsHumanUnclean(
                ReasonCode.UNKNOWN_INDEX.with("data stream " + UNKNOWN_STREAM)));
    assertThat(streams()).containsExactly(UNKNOWN_STREAM);
  }

  @Test
  void shouldDeleteNothingAndExitUncleanWhenAnotherJobHoldsTheState() throws Exception {
    // given
    restore(LISTED, COPIED_OC);
    final var executor = executor();
    TestFences.acquired(client, "other-job");

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result)
        .isInstanceOfSatisfying(
            ModeResult.NeedsHumanUnclean.class,
            unclean -> assertThat(unclean.reason()).startsWith(ReasonCode.SUPERSEDED.code()));
    assertThat(existing()).containsExactlyInAnyOrder(LISTED, COPIED_OC);
  }

  @Test
  void shouldDeleteNothingAndBeSupersededWhenAPodOfTheSameJobHoldsTheState() throws Exception {
    // given
    restore(LISTED, COPIED_OC);
    final var executor = executor();
    TestFences.acquired(client, "job");

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result)
        .isEqualTo(
            new ModeResult.Superseded(
                ReasonCode.SUPERSEDED.with(
                    "the state document is held by another pod of job job")));
    assertThat(existing()).containsExactlyInAnyOrder(LISTED, COPIED_OC);
  }

  @Test
  void shouldDeleteNothingAndBeSupersededWhenTheStateDocumentIsGone() throws Exception {
    // given
    restore(LISTED, COPIED_OC);
    final var executor = executor();
    client.delete(d -> d.index(StateStore.INDEX).id(StateStore.DOC_ID));

    // when
    final var result = executor.run(Group.OC);

    // then
    assertThat(result)
        .isEqualTo(
            new ModeResult.Superseded(ReasonCode.SUPERSEDED.with("the state document is missing")));
    assertThat(existing()).containsExactlyInAnyOrder(LISTED, COPIED_OC);
  }

  private static Fence fence() throws IOException {
    return TestFences.acquired(client, "job");
  }

  private static MigrateExecutor executor() throws IOException {
    return executor(fence());
  }

  private static MigrateExecutor executor(final Fence fence) {
    final var retrier = new Retrier();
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
        .map(DataStream::name)
        .filter(STREAMS::contains)
        .toList();
  }

  private static boolean stateDocumentExists() throws IOException {
    return client.exists(e -> e.index(StateStore.INDEX).id(StateStore.DOC_ID)).value();
  }
}
