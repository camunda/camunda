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
import co.elastic.clients.elasticsearch.indices.DataStream;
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
import io.camunda.migration.es9.migrate.MigrateExecutor.CleanupResult;
import io.camunda.migration.es9.model.Group;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Runs the cleanup of {@code migrate} against Elasticsearch 8.19 with ES 7-created indices. */
final class Es9MigrateCleanupIT extends Es7MigratedClusterIT {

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

  @BeforeAll
  static void createPre8IndicesOnEs7ThenStartEs8(@TempDir final Path repository) throws Exception {
    start(new Fixtures(FIXTURES, STREAMS, "*"), repository);
  }

  @AfterEach
  void removeEverythingTheTestAdded() throws Exception {
    final var url = elasticsearchUrl();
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
    final var url = elasticsearchUrl();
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

  @Test
  void shouldNotTreatADeleteOfAGoneIndexOrStreamAsAnError() throws Exception {
    // given
    final var deleter = new IndexDeleter(client, new Retrier(), fence());

    // when
    deleter.deleteIndex(LISTED);
    deleter.deleteDataStream(ILM_STREAM);

    // then
    assertThat(existing()).isEmpty();
  }

  private static CleanupResult cleanup(final Group group) throws IOException {
    final var executor = executor();
    return executor.cleanup(group, executor.classify(), executor.interrupted(group));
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
}
