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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch._types.ShardStatistics;
import co.elastic.clients.elasticsearch.cat.indices.IndicesRecord;
import co.elastic.clients.elasticsearch.indices.IndexSettings;
import co.elastic.clients.elasticsearch.indices.stats.ShardRouting;
import co.elastic.clients.elasticsearch.indices.stats.ShardRoutingState;
import co.elastic.clients.elasticsearch.indices.stats.ShardSequenceNumber;
import co.elastic.clients.elasticsearch.indices.stats.ShardStats;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import java.io.IOException;
import java.io.StringReader;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class ClusterInspectorTest {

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
  void shouldReadTheProgressOfAMarker() {
    // given
    final var mapper = new JacksonJsonpMapper();
    final var marker =
        JsonData.of(
            Map.of(
                "source_name",
                "source",
                "baselines",
                Map.of("0", 5, "1", 7),
                "copy_complete",
                true,
                "swap_started",
                false),
            mapper);

    // when
    final var parsed = ClusterInspector.parseMarker(marker);

    // then
    assertThat(parsed).isNotNull();
    assertThat(parsed.sourceName()).isEqualTo("source");
    assertThat(parsed.baselines()).containsExactlyInAnyOrderEntriesOf(Map.of("0", 5L, "1", 7L));
    assertThat(parsed.copyComplete()).isTrue();
    assertThat(parsed.swapStarted()).isFalse();
  }

  @Test
  void shouldTreatAMarkerWithoutProgressAsNotStarted() {
    // given
    final var marker =
        JsonData.of(
            Map.of("source_name", "source", "baselines", Map.of("0", 5)), new JacksonJsonpMapper());

    // when
    final var parsed = ClusterInspector.parseMarker(marker);

    // then
    assertThat(parsed).isNotNull();
    assertThat(parsed.copyComplete()).isFalse();
    assertThat(parsed.swapStarted()).isFalse();
  }

  @Test
  void shouldReadWhatTheCopyRecordedForTheClone() {
    // given
    final var marker =
        JsonData.of(
            Map.of(
                "source_name",
                "source",
                "baselines",
                Map.of("0", 5),
                "copy_complete",
                true,
                "doc_count",
                20,
                "aliases",
                Map.of("alias", Map.of("is_hidden", true)),
                "blocks",
                Map.of("index.blocks.read_only_allow_delete", "true"),
                "lifecycle",
                Map.of("index.lifecycle.name", "policy")),
            new JacksonJsonpMapper());

    // when
    final var parsed = ClusterInspector.parseMarker(marker);

    // then
    assertThat(parsed).isNotNull();
    assertThat(parsed.recorded()).isNotNull();
    assertThat(parsed.recorded().docCount()).isEqualTo(20);
    assertThat(parsed.recorded().aliases()).containsOnlyKeys("alias");
    assertThat(parsed.recorded().blocks())
        .containsExactlyEntriesOf(Map.of("index.blocks.read_only_allow_delete", "true"));
    assertThat(parsed.recorded().lifecycle())
        .containsExactlyEntriesOf(Map.of("index.lifecycle.name", "policy"));
  }

  @Test
  void shouldReadNothingRecordedFromAMarkerThatLacksIt() {
    // given
    final var marker =
        JsonData.of(
            Map.of("source_name", "source", "baselines", Map.of("0", 5), "doc_count", 20),
            new JacksonJsonpMapper());

    // when
    final var parsed = ClusterInspector.parseMarker(marker);

    // then
    assertThat(parsed).isNotNull();
    assertThat(parsed.recorded()).isNull();
  }

  @Test
  void shouldNotAcceptAMarkerWithoutBaselines() {
    // given
    final var marker = JsonData.of(Map.of("source_name", "source"), new JacksonJsonpMapper());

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
