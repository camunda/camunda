/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import static org.assertj.core.api.Assertions.assertThat;

import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.migration.es9.migrate.IndexCopier.Original;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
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
    assertThat(IndexCopier.failsVerification(sourceCount, tmpCount, changed)).isEqualTo(expected);
  }

  @Test
  void shouldCreateTheTempCopyWithoutReplicasAndWithoutWhatTheSourceOwns() throws IOException {
    // given
    final var original = new Original("zeebe-record-job_8.2.0_2023-01-01", state(SOURCE_STATE));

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
    final var original = new Original("source", state(SOURCE_STATE));

    // then
    assertThat(original.replicas()).isEqualTo(2);
  }

  @Test
  void shouldRecordWhatTheMarkerMustHoldToGiveTheSourceBack() throws IOException {
    // given
    final var original = new Original("source", state(SOURCE_STATE));

    // when
    final var recorded = JSON.valueToTree(original.recorded(42));

    // then
    assertThat(recorded.get(TmpCopy.Marker.DOC_COUNT).asLong()).isEqualTo(42);
    assertThat(
            recorded.get(TmpCopy.Marker.BLOCKS).get("index.blocks.read_only_allow_delete").asText())
        .isEqualTo("true");
    assertThat(recorded.get(TmpCopy.Marker.LIFECYCLE).get("index.lifecycle.name").asText())
        .isEqualTo("policy");
    final var alias = recorded.get(TmpCopy.Marker.ALIASES).get("alias-1");
    assertThat(alias.get("is_hidden").asBoolean()).isTrue();
    assertThat(alias.get("routing").asText()).isEqualTo("r1");
  }

  @Test
  void shouldSendAnEmptyMetaSoThatTheMarkerIsCleared() throws IOException {
    // when
    final var body = JSON.readTree(read(IndexCopier.metaBody(Map.of())));

    // then
    assertThat(body.get("_meta").isObject()).isTrue();
    assertThat(body.get("_meta").isEmpty()).isTrue();
  }

  @Test
  void shouldSendEveryMetaEntry() throws IOException {
    // given
    final var mapper = new JacksonJsonpMapper();
    final Map<String, JsonData> meta =
        Map.of("owner", JsonData.of("zeebe", mapper), "n", JsonData.of(Map.of("a", 1), mapper));

    // when
    final JsonNode body = JSON.readTree(read(IndexCopier.metaBody(meta)));

    // then
    assertThat(body.get("_meta").get("owner").asText()).isEqualTo("zeebe");
    assertThat(body.get("_meta").get("n").get("a").asInt()).isEqualTo(1);
  }

  private static IndexState state(final String json) {
    final var mapper = new JacksonJsonpMapper();
    try (final var parser = mapper.jsonProvider().createParser(new StringReader(json))) {
      return IndexState._DESERIALIZER.deserialize(parser, mapper);
    }
  }

  private static String read(final StringReader reader) throws IOException {
    final var writer = new StringWriter();
    reader.transferTo(writer);
    return writer.toString();
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "{\"failures\": [{\"cause\": {}}]} | true",
        "{\"failures\": []} | false",
        "{\"total\": 1} | false"
      })
  void shouldSeeFailuresOfAReindexResponse(final String response, final boolean expected) {
    // given
    final var data = JsonData.fromJson(response);

    // when / then
    assertThat(IndexCopier.hasFailures(data)).isEqualTo(expected);
  }

  @Test
  void shouldSeeNoFailuresWithoutAReindexResponse() {
    // when / then
    assertThat(IndexCopier.hasFailures(null)).isFalse();
  }
}
