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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.ClusterInspector.CopyState;
import io.camunda.migration.es9.es.Fence;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.IndexOperations;
import io.camunda.migration.es9.migrate.IndexCopier.IndexDescription;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.io.StringReader;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class IndexCopierTest {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String SOURCE_STATE =
      """
      {
        "aliases": {"alias-1": {"is_hidden": true, "routing": "r1"}},
        "mappings": {"_meta": {"owner": "zeebe"}},
        "settings": {"index": {
          "number_of_shards": "3",
          "number_of_replicas": "2",
          "creation_date": "1700000000000",
          "uuid": "abc",
          "provided_name": "zeebe-record-job_8.2.0_2023-01-01",
          "version": {"created": "7172999"},
          "blocks": {"read_only_allow_delete": "true"},
          "lifecycle": {"name": "policy"},
          "analysis": {"analyzer": {"a": {"type": "keyword"}}}
        }}
      }
      """;

  @ParameterizedTest
  @CsvSource({
    "5, 5, false, false",
    "5, 4, false, true",
    "4, 5, false, true",
    "5, 5, true, true",
    "5, 4, true, true"
  })
  void shouldFailVerificationWhenTheCountsDifferOrTheSourceChanged(
      final long sourceCount, final long tmpCount, final boolean changed, final boolean expected) {
    // when / then
    assertThat(IndexCopier.differsFromSource(sourceCount, tmpCount, changed)).isEqualTo(expected);
  }

  @ParameterizedTest
  @CsvSource({"5, 3, false, true", "5, 5, false, false", "5, 6, false, false", "5, 3, true, false"})
  void shouldReindexTheRestOnlyIntoACopyThatLacksDocumentsOfAnUnchangedSource(
      final long sourceCount, final long tmpCount, final boolean changed, final boolean expected) {
    // when / then
    assertThat(IndexCopier.needsReindexOfTheRest(sourceCount, tmpCount, changed))
        .isEqualTo(expected);
  }

  @Test
  void shouldWaitForTheCopyAgainWhenTheSourceRecoversBeforeItDecidesToHold() throws IOException {
    // given: the copy was green, then the source is unreadable when the state is read and has
    // recovered when the copier asks whether it is red, so one outage may have hit the copy too
    final var source = "zeebe-record-job_8.2.0_2023-01-01";
    final var tmp = TmpCopy.tmpName(source);
    final var marker = new TmpCopy.Marker(source, Map.of("0", 1L), true, true);
    final var readable =
        new CopyState(
            marker, true, TmpCopy.Source.builder().exists(true).pre8(true).nonEmpty(true).build());
    final var unreadable = new CopyState(marker, true, TmpCopy.Source.unreadable(true, false));
    final var ops = mock(IndexOperations.class);
    final var inspector = mock(ClusterInspector.class);
    final var stop = new IllegalStateException("stop");
    when(inspector.copyState(source)).thenReturn(readable, unreadable, readable).thenThrow(stop);
    when(inspector.isRed(source)).thenReturn(false);
    final var copier = new IndexCopier(ops, inspector, mock(IndexDeleter.class), mock(Fence.class));

    // when / then: the source is not deleted before the copy is green again
    assertThatThrownBy(() -> copier.copy(source)).isSameAs(stop);
    verify(ops, times(2)).awaitGreen(tmp);
  }

  @Test
  void shouldReadTheStateAgainEachTimeTheSourceIsUnreadableAndRecovers() throws IOException {
    // given: the source is unreadable twice and has recovered each time it is probed, with a
    // decision on a readable source in between
    final var source = "zeebe-record-job_8.2.0_2023-01-01";
    final var marker = new TmpCopy.Marker(source, Map.of("0", 1L), true, true);
    final var readable =
        new CopyState(
            marker, true, TmpCopy.Source.builder().exists(true).pre8(true).nonEmpty(true).build());
    final var unreadable = new CopyState(marker, true, TmpCopy.Source.unreadable(true, false));
    final var inspector = mock(ClusterInspector.class);
    final var stop = new IllegalStateException("stop");
    when(inspector.copyState(source)).thenReturn(unreadable, readable, unreadable).thenThrow(stop);
    when(inspector.isRed(source)).thenReturn(false);
    final var copier =
        new IndexCopier(
            mock(IndexOperations.class), inspector, mock(IndexDeleter.class), mock(Fence.class));

    // when / then: no HOLD, which outlives the Job, for an unchanged source
    assertThatThrownBy(() -> copier.copy(source)).isSameAs(stop);
  }

  @Test
  void shouldCreateTheTempCopyWithoutReplicasAndWithoutWhatTheSourceOwns() throws IOException {
    // given
    final var original =
        new IndexDescription("zeebe-record-job_8.2.0_2023-01-01", state(SOURCE_STATE));

    // when
    final var settings = JSON.readTree(original.settingsForTmp());

    // then
    assertThat(settings.get("number_of_replicas").asText()).isEqualTo("0");
    assertThat(settings.get("number_of_shards").asText()).isEqualTo("3");
    assertThat(settings.get("analysis").get("analyzer").has("a")).isTrue();
    assertThat(settings.fieldNames())
        .toIterable()
        .doesNotContain("version", "uuid", "creation_date", "provided_name", "blocks", "lifecycle");
  }

  @Test
  void shouldKeepTheReplicasOfTheSource() {
    // when
    final var original = new IndexDescription("source", state(SOURCE_STATE));

    // then
    assertThat(original.replicas()).isEqualTo(2);
  }

  @Test
  void shouldRecordWhatTheMarkerMustHoldToGiveTheSourceBack() throws IOException {
    // given
    final var original = new IndexDescription("source", state(SOURCE_STATE));

    // when
    final var cloneSpec = original.cloneSpec(42);

    // then
    assertThat(cloneSpec.docCount()).isEqualTo(42);
    assertThat(cloneSpec.blocks()).containsEntry("index.blocks.read_only_allow_delete", "true");
    assertThat(cloneSpec.lifecycle()).containsEntry("index.lifecycle.name", "policy");
    final var alias = JSON.valueToTree(cloneSpec.aliases().get("alias-1"));
    assertThat(alias.get("is_hidden").asBoolean()).isTrue();
    assertThat(alias.get("routing").asText()).isEqualTo("r1");
  }

  private static IndexState state(final String json) {
    final var mapper = new JacksonJsonpMapper();
    try (final var parser = mapper.jsonProvider().createParser(new StringReader(json))) {
      return IndexState._DESERIALIZER.deserialize(parser, mapper);
    }
  }
}
