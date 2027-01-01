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
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ShardStatistics;
import co.elastic.clients.elasticsearch.cat.indices.IndicesRecord;
import co.elastic.clients.elasticsearch.indices.IndexSettings;
import co.elastic.clients.elasticsearch.indices.stats.ShardRouting;
import co.elastic.clients.elasticsearch.indices.stats.ShardRoutingState;
import co.elastic.clients.elasticsearch.indices.stats.ShardSequenceNumber;
import co.elastic.clients.elasticsearch.indices.stats.ShardStats;
import co.elastic.clients.elasticsearch.snapshot.SnapshotStatusRequest;
import co.elastic.clients.elasticsearch.snapshot.SnapshotStatusResponse;
import co.elastic.clients.elasticsearch.snapshot.Status;
import co.elastic.clients.elasticsearch.tasks.ListRequest;
import co.elastic.clients.elasticsearch.tasks.ListResponse;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.util.ObjectBuilder;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.io.StringReader;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentMatchers;

final class ClusterInspectorTest {

  @Test
  void shouldNameTheRunningSnapshotsByRepositoryAndSnapshot() throws IOException {
    // given
    final var client = mock(ElasticsearchClient.class, RETURNS_DEEP_STUBS);
    final var running = mock(Status.class);
    when(running.repository()).thenReturn("repo");
    when(running.snapshot()).thenReturn("snap-1");
    final var response = mock(SnapshotStatusResponse.class);
    when(response.snapshots()).thenReturn(List.of(running));
    when(client
            .snapshot()
            .status(
                ArgumentMatchers
                    .<Function<SnapshotStatusRequest.Builder, ObjectBuilder<SnapshotStatusRequest>>>
                        any()))
        .thenReturn(response);

    // when
    final var snapshots = new ClusterInspector(client, new Retrier()).runningSnapshots();

    // then
    assertThat(snapshots).containsExactly("repo/snap-1");
  }

  @Test
  void shouldCountAForeignChildTaskWhoseParentIsNotInTheListing() throws IOException {
    // given: the parent is of another action, so the listing holds only the child
    final var inspector =
        inspectorListing(
            task(
                "n1:5",
                "indices:data/write/update/byquery",
                "n1:1",
                Map.of("X-Opaque-Id", "other")));

    // when
    final var tasks = inspector.foreignWriteTasks();

    // then
    assertThat(tasks).containsExactly("indices:data/write/update/byquery n1:5");
  }

  @Test
  void shouldNotCountTheReindexTasksOfThisMigratorNorTheirSlices() throws IOException {
    // given
    final var inspector =
        inspectorListing(
            task(
                "n1:6",
                "indices:data/write/reindex",
                null,
                Map.of("X-Opaque-Id", "es9-migration-a")),
            task(
                "n1:7",
                "indices:data/write/reindex",
                "n1:6",
                Map.of("X-Opaque-Id", "es9-migration-a")));

    // when
    final var tasks = inspector.foreignWriteTasks();

    // then
    assertThat(tasks).isEmpty();
  }

  @Test
  void shouldCountATaskWithoutAnOpaqueId() throws IOException {
    // given
    final var inspector =
        inspectorListing(task("n1:8", "indices:data/write/reindex", null, Map.of()));

    // when
    final var tasks = inspector.foreignWriteTasks();

    // then
    assertThat(tasks).containsExactly("indices:data/write/reindex n1:8");
  }

  private static ClusterInspector inspectorListing(final String... tasks) throws IOException {
    final var json = "{\"nodes\":{\"n1\":{\"tasks\":{" + String.join(",", tasks) + "}}}}";
    final var mapper = new JacksonJsonpMapper();
    final ListResponse listing;
    try (final var parser = mapper.jsonProvider().createParser(new StringReader(json))) {
      listing = ListResponse._DESERIALIZER.deserialize(parser, mapper);
    }
    final var client = mock(ElasticsearchClient.class, RETURNS_DEEP_STUBS);
    when(client
            .tasks()
            .list(
                ArgumentMatchers.<Function<ListRequest.Builder, ObjectBuilder<ListRequest>>>any()))
        .thenReturn(listing);
    return new ClusterInspector(client, new Retrier());
  }

  private static String task(
      final String id,
      final String action,
      final @Nullable String parent,
      final Map<String, String> headers) {
    final var parentField = parent == null ? "" : ",\"parent_task_id\":\"" + parent + "\"";
    final var headerFields =
        headers.entrySet().stream()
            .map(e -> "\"" + e.getKey() + "\":\"" + e.getValue() + "\"")
            .collect(Collectors.joining(","));
    return """
    "%s":{"node":"n1","id":%s,"type":"transport","action":"%s","start_time_in_millis":0,"running_time_in_nanos":0,"cancellable":true%s,"headers":{%s}}\
    """
        .formatted(id, id.substring(3), action, parentField, headerFields);
  }

  @Test
  void shouldAcceptAnAnswerFromEveryShard() {
    // given
    final var shards = ShardStatistics.of(s -> s.total(3).successful(3).failed(0));

    // when / then
    assertThatCode(() -> ClusterInspector.requireNoFailedShards(shards, "index"))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldFailWhenAShardDidNotAnswer() {
    // given: HTTP 200 with a failed shard counts too few documents
    final var shards = ShardStatistics.of(s -> s.total(3).successful(2).failed(1));

    // when / then
    assertThatThrownBy(() -> ClusterInspector.requireNoFailedShards(shards, "index"))
        .isInstanceOf(IOException.class)
        .hasMessage("1 of 3 shards of index failed to answer");
  }

  @ParameterizedTest
  @CsvSource({
    "es9-migration-tmp-a, es9-migration-tmp-a, true",
    "es9-migration-tmp-a, es9-migration-tmp-b, false",
    ", es9-migration-tmp-a, false"
  })
  void shouldRecognizeAHalfClonedIndexByTheCopyItIsResizedFrom(
      final @Nullable String resizedFrom, final String copy, final boolean expected) {
    // given: the settings of an index whose shards have not started yet
    final var resize =
        resizedFrom == null ? "" : ",\"resize\":{\"source\":{\"name\":\"" + resizedFrom + "\"}}";
    final var json = "{\"number_of_shards\":\"1\"" + resize + "}";
    final var mapper = new JacksonJsonpMapper();
    final IndexSettings settings;
    try (final var parser = mapper.jsonProvider().createParser(new StringReader(json))) {
      settings = IndexSettings._DESERIALIZER.deserialize(parser, mapper);
    }

    // when / then
    assertThat(ClusterInspector.isResizedFrom(settings, copy)).isEqualTo(expected);
  }

  @Test
  void shouldReadAMarkerFromTheMappingOfAnIndex() {
    // given
    final var marker =
        JsonData.of(
            Map.of("source_name", "source", "baselines", Map.of("0", 5)), new JacksonJsonpMapper());

    // when / then
    assertThat(ClusterInspector.parseMarker(marker))
        .isEqualTo(new TmpCopy.Marker("source", Map.of("0", 5L), false, false));
  }

  @Test
  void shouldNotAcceptAMarkerThatIsNotAnObject() {
    // given
    final var marker = JsonData.of("not an object", new JacksonJsonpMapper());

    // when / then
    assertThat(ClusterInspector.parseMarker(marker)).isNull();
  }

  @Test
  void shouldReadTheSizeOfTheIndex() {
    // given
    final var record = IndicesRecord.of(r -> r.priStoreSize("1234"));

    // when / then
    assertThat(ClusterInspector.sizeBytes(record)).isEqualTo(1234);
  }

  @Test
  void shouldReportAnUnknownSizeAsMinusOne() {
    // when / then
    assertThat(ClusterInspector.sizeBytes(null)).isEqualTo(-1);
    assertThat(ClusterInspector.sizeBytes(IndicesRecord.of(r -> r))).isEqualTo(-1);
  }

  @Test
  void shouldNotSeeAChangeWhenEveryPrimaryIsWhereItWas() {
    // given: the replica is ahead on purpose, only the primary counts
    final var shards = Map.of("0", List.of(replica(9), primary(5)), "1", List.of(primary(7)));

    // when / then
    assertThat(ClusterInspector.differs(shards, Map.of("0", 5L, "1", 7L))).isFalse();
  }

  @Test
  void shouldSeeAChangeWhenAPrimaryMoved() {
    // given
    final var shards = Map.of("0", List.of(primary(6)), "1", List.of(primary(7)));

    // when / then
    assertThat(ClusterInspector.differs(shards, Map.of("0", 5L, "1", 7L))).isTrue();
  }

  @Test
  void shouldSeeAChangeWhenTheShardsAreNotTheBaselineShards() {
    // given
    final var shards = Map.of("0", List.of(primary(5)));

    // when / then
    assertThat(ClusterInspector.differs(shards, Map.of("0", 5L, "1", 7L))).isTrue();
    assertThat(ClusterInspector.differs(shards, Map.of("1", 5L))).isTrue();
  }

  @Test
  void shouldSeeAChangeWhenAPrimaryHasNoSequenceNumberAnymore() {
    // given
    final var primaryRouting = routing(true);
    final var noSeqNo = mock(ShardStats.class);
    when(noSeqNo.routing()).thenReturn(primaryRouting);

    // when / then
    assertThat(ClusterInspector.differs(Map.of("0", List.of(noSeqNo)), Map.of("0", 5L))).isTrue();
  }

  @Test
  void shouldReadTheBaselineOfEveryPrimary() {
    // given
    final var shards = Map.of("0", List.of(replica(9), primary(5)), "1", List.of(primary(7)));

    // when / then
    assertThat(ClusterInspector.baselines(shards, "index")).isEqualTo(Map.of("0", 5L, "1", 7L));
  }

  @Test
  void shouldRefuseBaselinesWhenAShardHasNoSequenceNumber() {
    // given
    final var primaryRouting = routing(true);
    final var noSeqNo = mock(ShardStats.class);
    when(noSeqNo.routing()).thenReturn(primaryRouting);

    // when / then
    assertThatThrownBy(() -> ClusterInspector.baselines(Map.of("0", List.of(noSeqNo)), "index"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no sequence number");
  }

  @Test
  void shouldRefuseAShardWithMoreThanOnePrimary() {
    // given
    final var shards = Map.of("0", List.of(primary(5), primary(5)));

    // when / then
    assertThatThrownBy(() -> ClusterInspector.baselines(shards, "index"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("2 primary copies");
    assertThatThrownBy(() -> ClusterInspector.differs(shards, Map.of("0", 5L)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("2 primary copies");
  }

  private static ShardStats primary(final long maxSeqNo) {
    return shard(true, maxSeqNo);
  }

  private static ShardStats replica(final long maxSeqNo) {
    return shard(false, maxSeqNo);
  }

  private static ShardStats shard(final boolean primary, final long maxSeqNo) {
    final var stats = mock(ShardStats.class);
    when(stats.routing()).thenReturn(routing(primary));
    when(stats.seqNo())
        .thenReturn(
            ShardSequenceNumber.of(
                n -> n.maxSeqNo(maxSeqNo).localCheckpoint(0).globalCheckpoint(0)));
    return stats;
  }

  private static ShardRouting routing(final boolean primary) {
    return ShardRouting.of(r -> r.node("node").primary(primary).state(ShardRoutingState.Started));
  }
}
