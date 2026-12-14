/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.schema.utils;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class NonAdditiveSchemaChangesTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static final String PREVIOUS_INDEX =
      """
      {
        "mappings": {
          "dynamic": "strict",
          "properties": {
            "key": { "type": "long" },
            "name": {
              "type": "keyword",
              "fields": { "text": { "type": "text" } }
            },
            "address": {
              "properties": { "city": { "type": "keyword" } }
            }
          }
        },
        "settings": {
          "index": {
            "analysis": {
              "normalizer": {
                "case_insensitive": { "type": "custom", "filter": ["lowercase"] }
              }
            }
          }
        }
      }
      """;

  @Test
  void shouldFindNoChangesInSameSchema() throws JsonProcessingException {
    assertThat(changesTo(PREVIOUS_INDEX)).isEmpty();
  }

  @Test
  void shouldAllowAddedIndex() throws JsonProcessingException {
    // given
    final var previous = Map.of("index-1.0.0_", MAPPER.readTree(PREVIOUS_INDEX));
    final var current =
        Map.of(
            "index-1.0.0_", MAPPER.readTree(PREVIOUS_INDEX),
            "other-1.0.0_", MAPPER.readTree(PREVIOUS_INDEX));

    // when
    final var changes = NonAdditiveSchemaChanges.between(previous, current);

    // then
    assertThat(changes).isEmpty();
  }

  @Test
  void shouldAllowAddedField() throws JsonProcessingException {
    final var current =
        edit(PREVIOUS_INDEX, "/mappings/properties", "added", "{\"type\":\"long\"}");

    assertThat(changesTo(current)).isEmpty();
  }

  @Test
  void shouldAllowAddedObjectField() throws JsonProcessingException {
    final var current =
        edit(
            PREVIOUS_INDEX,
            "/mappings/properties/address/properties",
            "zip",
            "{\"type\":\"long\"}");

    assertThat(changesTo(current)).isEmpty();
  }

  @Test
  void shouldAllowAddedMultiField() throws JsonProcessingException {
    final var current =
        edit(PREVIOUS_INDEX, "/mappings/properties/name/fields", "raw", "{\"type\":\"keyword\"}");

    assertThat(changesTo(current)).isEmpty();
  }

  @Test
  void shouldAllowAddedAnalysisSetting() throws JsonProcessingException {
    final var current =
        edit(
            PREVIOUS_INDEX,
            "/settings/index/analysis/normalizer",
            "other",
            "{\"type\":\"custom\"}");

    assertThat(changesTo(current)).isEmpty();
  }

  @Test
  void shouldReportRemovedIndex() throws JsonProcessingException {
    // given
    final var previous = Map.of("index-1.0.0_", MAPPER.readTree(PREVIOUS_INDEX));
    final var current = Map.of("index-1.1.0_", MAPPER.readTree(PREVIOUS_INDEX));

    // when
    final var changes = NonAdditiveSchemaChanges.between(previous, current);

    // then
    assertThat(changes)
        .containsExactly("index-1.0.0_ removed, renamed or its version part changed");
  }

  @Test
  void shouldReportRemovedField() throws JsonProcessingException {
    final var current = remove(PREVIOUS_INDEX, "/mappings/properties", "key");

    assertThat(changesTo(current)).containsExactly("removed index/mappings/properties/key");
  }

  @Test
  void shouldReportRemovedObjectField() throws JsonProcessingException {
    final var current = remove(PREVIOUS_INDEX, "/mappings/properties/address/properties", "city");

    assertThat(changesTo(current))
        .containsExactly("removed index/mappings/properties/address/properties/city");
  }

  @Test
  void shouldReportRemovedMultiField() throws JsonProcessingException {
    final var current = remove(PREVIOUS_INDEX, "/mappings/properties/name/fields", "text");

    assertThat(changesTo(current))
        .containsExactly("removed index/mappings/properties/name/fields/text");
  }

  @Test
  void shouldReportChangedFieldType() throws JsonProcessingException {
    final var current = edit(PREVIOUS_INDEX, "/mappings/properties/key", "type", "\"keyword\"");

    assertThat(changesTo(current))
        .containsExactly("changed index/mappings/properties/key/type from \"long\" to \"keyword\"");
  }

  @Test
  void shouldReportAddedParameterToExistingField() throws JsonProcessingException {
    final var current = edit(PREVIOUS_INDEX, "/mappings/properties/key", "index", "false");

    assertThat(changesTo(current))
        .containsExactly(
            "added parameter index/mappings/properties/key/index to an existing field");
  }

  @Test
  void shouldReportChangedMappingSetting() throws JsonProcessingException {
    final var current = edit(PREVIOUS_INDEX, "/mappings", "dynamic", "\"true\"");

    assertThat(changesTo(current))
        .containsExactly("changed index/mappings/dynamic from \"strict\" to \"true\"");
  }

  @Test
  void shouldReportChangedAnalysisSetting() throws JsonProcessingException {
    final var current =
        edit(
            PREVIOUS_INDEX,
            "/settings/index/analysis/normalizer/case_insensitive",
            "filter",
            "[\"uppercase\"]");

    assertThat(changesTo(current))
        .containsExactly(
            "changed index/settings/index/analysis/normalizer/case_insensitive/filter"
                + " from [\"lowercase\"] to [\"uppercase\"]");
  }

  @Test
  void shouldReportRemovedAnalysisSetting() throws JsonProcessingException {
    final var current =
        remove(PREVIOUS_INDEX, "/settings/index/analysis/normalizer", "case_insensitive");

    assertThat(changesTo(current))
        .containsExactly("removed index/settings/index/analysis/normalizer/case_insensitive");
  }

  private static List<String> changesTo(final String currentIndex) throws JsonProcessingException {
    return NonAdditiveSchemaChanges.between(
        Map.of("index", MAPPER.readTree(PREVIOUS_INDEX)),
        Map.of("index", MAPPER.readTree(currentIndex)));
  }

  private static String edit(
      final String index, final String objectPath, final String key, final String valueJson)
      throws JsonProcessingException {
    final var root = MAPPER.readTree(index);
    root.withObject(objectPath).set(key, MAPPER.readTree(valueJson));
    return root.toString();
  }

  private static String remove(final String index, final String objectPath, final String key)
      throws JsonProcessingException {
    final var root = MAPPER.readTree(index);
    root.withObject(objectPath).remove(key);
    return root.toString();
  }
}
