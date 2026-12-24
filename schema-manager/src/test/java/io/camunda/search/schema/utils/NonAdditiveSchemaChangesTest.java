/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.schema.utils;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NonAdditiveSchemaChangesTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @ParameterizedTest
  @ValueSource(
      strings = {
        "base.json",
        "added-field.json",
        "added-object-field.json",
        "added-multi-field.json",
        "added-analysis-setting.json",
        "added-alias.json",
        "added-analyzer-named-like-tokenizer.json"
      })
  void shouldAllowAdditiveChange(final String currentIndex) throws IOException {
    assertThat(changesTo(currentIndex)).isEmpty();
  }

  @Test
  void shouldAllowFirstDefinitionsInEmptyContainers() throws IOException {
    assertThat(changesBetween("empty.json", "base.json")).isEmpty();
  }

  @Test
  void shouldAllowAddedIndex() throws IOException {
    // given
    final var previous = Map.of("index-1.0.0_", read("base.json"));
    final var current =
        Map.of("index-1.0.0_", read("base.json"), "other-1.0.0_", read("base.json"));

    // when
    final var changes = NonAdditiveSchemaChanges.between(previous, current);

    // then
    assertThat(changes).isEmpty();
  }

  @Test
  void shouldReportRemovedIndex() throws IOException {
    // given
    final var previous = Map.of("index-1.0.0_", read("base.json"));
    final var current = Map.of("other-1.0.0_", read("base.json"));

    // when
    final var changes = NonAdditiveSchemaChanges.between(previous, current);

    // then
    assertThat(changes)
        .containsExactly("index-1.0.0_ removed, renamed or its version part changed");
  }

  @Test
  void shouldReportChangedIndexVersion() throws IOException {
    // given
    final var previous = Map.of("index-1.0.0_", read("base.json"));
    final var current = Map.of("index-1.1.0_", read("base.json"));

    // when
    final var changes = NonAdditiveSchemaChanges.between(previous, current);

    // then
    assertThat(changes)
        .containsExactly("index-1.0.0_ removed, renamed or its version part changed");
  }

  @Test
  void shouldReportRemovedField() throws IOException {
    assertThat(changesTo("removed-field.json"))
        .containsExactly("removed index/mappings/properties/key/type");
  }

  @Test
  void shouldReportRemovedObjectField() throws IOException {
    assertThat(changesTo("removed-object-field.json"))
        .containsExactly("removed index/mappings/properties/address/properties/city/type");
  }

  @Test
  void shouldReportRemovedMultiField() throws IOException {
    assertThat(changesTo("removed-multi-field.json"))
        .containsExactly("removed index/mappings/properties/name/fields/text/type");
  }

  @Test
  void shouldReportChangedFieldType() throws IOException {
    assertThat(changesTo("changed-field-type.json"))
        .containsExactly("changed index/mappings/properties/key/type from \"long\" to \"keyword\"");
  }

  @Test
  void shouldReportChangedObjectFieldType() throws IOException {
    assertThat(changesTo("changed-object-field-type.json"))
        .containsExactly(
            "changed index/mappings/properties/address/properties/city/type"
                + " from \"keyword\" to \"text\"");
  }

  @Test
  void shouldReportChangedMultiFieldType() throws IOException {
    assertThat(changesTo("changed-multi-field-type.json"))
        .containsExactly(
            "changed index/mappings/properties/name/fields/text/type from \"text\" to \"keyword\"");
  }

  @Test
  void shouldReportAddedParameterToExistingField() throws IOException {
    assertThat(changesTo("added-field-parameter.json"))
        .containsExactly(
            "added parameter index/mappings/properties/key/index"
                + " to existing index/mappings/properties/key");
  }

  @Test
  void shouldReportAddedMappingOption() throws IOException {
    assertThat(changesTo("added-mapping-option.json"))
        .containsExactly(
            "added parameter index/mappings/_source/enabled to existing index/mappings");
  }

  @Test
  void shouldReportChangedMappingSetting() throws IOException {
    assertThat(changesTo("changed-mapping-setting.json"))
        .containsExactly("changed index/mappings/dynamic from \"strict\" to \"true\"");
  }

  @Test
  void shouldReportRemovedAnalysisSetting() throws IOException {
    assertThat(changesTo("removed-analysis-setting.json"))
        .containsExactly(
            "removed index/settings/index/analysis/tokenizer/path_hierarchy/delimiter");
  }

  @Test
  void shouldReportChangedAnalysisSetting() throws IOException {
    assertThat(changesTo("changed-analysis-setting.json"))
        .containsExactly(
            "changed index/settings/index/analysis/tokenizer/path_hierarchy/delimiter"
                + " from \"/\" to \"|\"");
  }

  @Test
  void shouldReportAddedParameterToExistingAnalysisDefinition() throws IOException {
    assertThat(changesTo("added-analysis-parameter.json"))
        .containsExactly(
            "added parameter index/settings/index/analysis/tokenizer/path_hierarchy/skip"
                + " to existing index/settings/index/analysis/tokenizer/path_hierarchy");
  }

  @Test
  void shouldReportAddedDefaultAnalyzer() throws IOException {
    assertThat(changesTo("added-default-analyzer.json"))
        .containsExactly(
            "added parameter index/settings/index/analysis/analyzer/default/type"
                + " to existing index/settings/index/analysis/analyzer/default");
  }

  @Test
  void shouldReportAddedDefaultSearchQuotedAnalyzer() throws IOException {
    assertThat(changesTo("added-default-search-quoted-analyzer.json"))
        .containsExactly(
            "added parameter index/settings/index/analysis/analyzer/default_search_quoted/type"
                + " to existing index/settings/index/analysis/analyzer/default_search_quoted");
  }

  @Test
  void shouldReportOverriddenBuiltInDefinitionThatIsReferenced() throws IOException {
    assertThat(changesTo("overridden-built-in-filter.json"))
        .containsExactly(
            "added parameter index/settings/index/analysis/filter/lowercase/type"
                + " to existing index/settings/index/analysis/filter/lowercase");
  }

  @Test
  void shouldReportAddedParameterToExistingAlias() throws IOException {
    assertThat(changesTo("added-alias-filter.json"))
        .containsExactly(
            "added parameter index/aliases/index-alias/filter/term/properties/value"
                + " to existing index/aliases/index-alias");
  }

  @Test
  void shouldReportRemovedAlias() throws IOException {
    assertThat(changesTo("removed-alias.json"))
        .containsExactly("removed index/aliases/index-alias");
  }

  /** Compares the base index with the given one, both under the name "index". */
  private static List<String> changesTo(final String currentIndex) throws IOException {
    return changesBetween("base.json", currentIndex);
  }

  private static List<String> changesBetween(final String previousIndex, final String currentIndex)
      throws IOException {
    return NonAdditiveSchemaChanges.between(
        Map.of("index", read(previousIndex)), Map.of("index", read(currentIndex)));
  }

  private static JsonNode read(final String file) throws IOException {
    try (final var json =
        NonAdditiveSchemaChangesTest.class.getResourceAsStream(
            "/non-additive-schema-changes/" + file)) {
      return MAPPER.readTree(json);
    }
  }
}
