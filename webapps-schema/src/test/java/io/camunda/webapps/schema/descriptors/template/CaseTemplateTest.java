/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.webapps.schema.descriptors.template;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.introspect.BeanPropertyDefinition;
import io.camunda.webapps.schema.entities.cases.CaseEntity;
import io.camunda.webapps.schema.entities.cases.CaseStageEntity;
import java.io.IOException;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * The case index holds the cases and their stages, so the mapping covers both entities. The
 * Elasticsearch and OpenSearch templates are the same file content, which {@code
 * SecondaryStorageSchemaConstraintsTest} checks, so this test reads the Elasticsearch one.
 */
class CaseTemplateTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final CaseTemplate template = new CaseTemplate("", true);

  @Test
  void shouldMapEveryEntityPropertyAndNothingElse() throws IOException {
    // given
    final var mappedFields = fieldNames(readProperties());

    // when / then
    assertThat(mappedFields)
        .as("strict mappings reject unmapped properties, so entity and mapping must match")
        .isEqualTo(entityProperties());
  }

  @Test
  void shouldJoinTheStagesToTheirCase() throws IOException {
    // given
    final var join = readProperties().path("join");

    // when / then
    assertThat(join.path("type").asText())
        .as("a join lets one filter match the element id and the state on the same stage")
        .isEqualTo("join");
    assertThat(join.path("relations").path(CaseTemplate.CASE_JOIN_RELATION))
        .extracting(JsonNode::asText)
        .containsExactly(CaseTemplate.STAGE_JOIN_RELATION);
    assertThat(join.path("relations").size()).isEqualTo(1);
  }

  @Test
  void shouldStoreTheKeysAsLongSoThatTheyCanBeRangedAndSortedNumerically() throws IOException {
    // given
    final var properties = readProperties();

    // when / then
    for (final var field : Set.of("caseKey", "processInstanceKey", "rootProcessInstanceKey")) {
      assertThat(properties.path(field).path("type").asText()).as(field).isEqualTo("long");
    }
  }

  @Test
  void shouldIndexEveryField() throws IOException {
    // given
    final var properties = readProperties();

    // when
    final var notIndexed =
        entityProperties().stream()
            .filter(field -> !properties.path(field).path("index").asBoolean(true))
            .collect(Collectors.toSet());

    // then
    assertThat(notIndexed).as("every field is filtered or sorted on").isEmpty();
  }

  @Test
  void shouldMapTheFieldsTheDescriptorUsesForCleanupAndTenancy() throws IOException {
    // given
    final var properties = readProperties();

    // when / then
    assertThat(properties.has(template.getProcessInstanceDependantField())).isTrue();
    assertThat(properties.has(template.getRootProcessInstanceKeyField())).isTrue();
    assertThat(template.getTenantIdField()).hasValue("tenantId");
    assertThat(properties.has("tenantId")).isTrue();
  }

  @Test
  void shouldNameEveryFieldConstantAfterTheMapping() throws IOException {
    // given
    final var properties = readProperties();

    // when / then
    for (final var field :
        Set.of(
            CaseTemplate.CASE_KEY,
            CaseTemplate.PROCESS_DEFINITION_ID,
            CaseTemplate.BUSINESS_ID,
            CaseTemplate.TITLE,
            CaseTemplate.JOIN,
            CaseTemplate.ELEMENT_ID,
            CaseTemplate.NAME,
            CaseTemplate.START,
            CaseTemplate.ALTERNATIVE,
            CaseTemplate.NEXT_STAGE_IDS,
            CaseTemplate.STATE)) {
      assertThat(properties.has(field)).as(field).isTrue();
    }
  }

  private JsonNode readProperties() throws IOException {
    try (final var stream =
        CaseTemplateTest.class.getResourceAsStream(template.getMappingsClasspathFilename())) {
      assertThat(stream).as(template.getMappingsClasspathFilename()).isNotNull();
      return MAPPER.readTree(stream).path("mappings").path("properties");
    }
  }

  private static Set<String> entityProperties() {
    return Stream.<Class<?>>of(CaseEntity.class, CaseStageEntity.class)
        .flatMap(
            type ->
                MAPPER
                    .getSerializationConfig()
                    .introspect(MAPPER.constructType(type))
                    .findProperties()
                    .stream())
        .map(BeanPropertyDefinition::getName)
        .collect(Collectors.toSet());
  }

  private static Set<String> fieldNames(final JsonNode properties) {
    final var names = new HashSet<String>();
    properties.fieldNames().forEachRemaining(names::add);
    return names;
  }
}
