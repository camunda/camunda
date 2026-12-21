/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.schema;

import static io.camunda.search.schema.utils.SchemaTestUtil.createTestIndexDescriptor;
import static io.camunda.search.schema.utils.SchemaTestUtil.createTestTemplateDescriptor;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.search.schema.exceptions.IndexSchemaValidationException;
import io.camunda.search.test.utils.TestObjectMapper;
import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

public class IndexSchemaValidatorTest {

  private static final ObjectMapper MAPPER = TestObjectMapper.objectMapper();

  private static final IndexSchemaValidator VALIDATOR =
      new IndexSchemaValidator(TestObjectMapper.objectMapper());

  @Test
  void shouldDetectIndexWithAddedProperty() throws IOException {
    // given
    final var index = createTestIndexDescriptor("index_name", "/mappings-added-property.json");
    final var currentIndices =
        Map.of(
            index.getFullQualifiedName(),
            jsonToIndexMappingProperties("/mappings.json", index.getFullQualifiedName()));

    // when
    final var difference = VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of());

    // then
    assertThat(difference)
        .containsExactly(
            entry(
                index,
                Set.of(
                    new IndexMappingProperty.Builder()
                        .name("foo")
                        .typeDefinition(Map.of("type", "text"))
                        .build())));
  }

  @Test
  public void shouldDetectAnAddedIndexPropertyOnTwoIndicesWithMissingField() throws IOException {
    // given
    final var index = createTestIndexDescriptor("qualified_name", "/mappings-added-property.json");
    final var fullQualifiedName = index.getFullQualifiedName();
    // a schema with two indices that has a missing field
    final var currentIndices =
        Map.of(
            fullQualifiedName,
            jsonToIndexMappingProperties("/mappings.json", fullQualifiedName),
            fullQualifiedName + "_2",
            jsonToIndexMappingProperties("/mappings.json", fullQualifiedName + "_2"));

    // when
    final var difference = VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of());

    // then
    assertThat(difference)
        .containsExactly(
            entry(
                index,
                Set.of(
                    new IndexMappingProperty.Builder()
                        .name("foo")
                        .typeDefinition(Map.of("type", "text"))
                        .build())));
  }

  @Test
  void shouldValidateSameIndexWithNoDifferences() throws IOException {
    // given
    final var currentIndices =
        Map.of("qualified_name", jsonToIndexMappingProperties("/mappings.json", "qualified_name"));

    // when
    final var index = createTestIndexDescriptor("index_name", "/mappings.json");

    // then
    final var difference = VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of());

    assertThat(difference).isEmpty();
  }

  @Test
  void shouldIgnoreNotCreatedIndicesFromValidation() {

    // given, when, then
    final var index = createTestIndexDescriptor("index_name", "/mappings.json");
    final var difference = VALIDATOR.validateIndexMappings(Map.of(), Set.of(index), Map.of());

    assertThat(difference).isEmpty();
  }

  @Test
  public void shouldDetectAmbiguousIndexDifference() throws IOException {
    // given
    final var currentIndex = createTestIndexDescriptor("index_name", "/mappings.json");
    final var qualifiedName = currentIndex.getFullQualifiedName();
    final var currentIndices =
        Map.of(
            qualifiedName,
            jsonToIndexMappingProperties("/mappings-deleted-property.json", qualifiedName),
            qualifiedName + "_2",
            jsonToIndexMappingProperties(
                "/mappings-deleted-different-property.json", qualifiedName + "_2"));

    // when
    // then
    assertThatThrownBy(
            () -> VALIDATOR.validateIndexMappings(currentIndices, Set.of(currentIndex), Map.of()))
        .isInstanceOf(IndexSchemaValidationException.class)
        .hasMessageContaining("Ambiguous schema update.")
        .hasMessageContaining(qualifiedName)
        .hasMessageContaining(qualifiedName + "_2");
  }

  @Test
  public void shouldDetectAmbiguousIndexDifferenceCaseWithDynamicProperties() throws IOException {
    // given
    final var indexMapping =
        createTestIndexDescriptor("index_name", "/mappings-dynamic-property.json");
    final String fullQualifiedName = indexMapping.getFullQualifiedName();
    // both indices also differ from the descriptor in "world"'s dynamic sub-properties (noise,
    // filtered out), but have genuinely different, non-dynamic types for "hello" - a real,
    // distinct difference each - so this must still be reported as ambiguous
    final var currentIndices =
        Map.of(
            fullQualifiedName,
            new IndexMapping.Builder()
                .indexName(fullQualifiedName)
                .properties(
                    Set.of(
                        new IndexMappingProperty.Builder()
                            .name("hello")
                            .typeDefinition(Map.of("type", "keyword"))
                            .build(),
                        new IndexMappingProperty.Builder()
                            .name("world")
                            .typeDefinition(
                                Map.of(
                                    "type",
                                    "object",
                                    "dynamic",
                                    true,
                                    "properties",
                                    Map.of("header1", Map.of("type", "keyword"))))
                            .build()))
                .dynamic("strict")
                .build(),
            fullQualifiedName + "_2",
            new IndexMapping.Builder()
                .indexName(fullQualifiedName + "_2")
                .properties(
                    Set.of(
                        new IndexMappingProperty.Builder()
                            .name("hello")
                            .typeDefinition(Map.of("type", "integer"))
                            .build(),
                        new IndexMappingProperty.Builder()
                            .name("world")
                            .typeDefinition(Map.of("type", "object", "dynamic", true))
                            .build()))
                .dynamic("strict")
                .build());

    // when
    // then
    assertThatThrownBy(
            () -> VALIDATOR.validateIndexMappings(currentIndices, Set.of(indexMapping), Map.of()))
        .isInstanceOf(IndexSchemaValidationException.class)
        .hasMessageContaining("Ambiguous schema update.")
        .hasMessageContaining(fullQualifiedName)
        .hasMessageContaining(fullQualifiedName + "_2");
  }

  @Test
  public void shouldSkipIndexDifferenceWhenRelatesToDynamicProperty() throws IOException {
    // given
    final var indexMapping =
        createTestIndexDescriptor("index_name", "/mappings-dynamic-property-added.json");
    final String fullQualifiedName = indexMapping.getFullQualifiedName();
    final var currentIndices =
        Map.of(
            fullQualifiedName,
            jsonToIndexMappingProperties("/mappings-dynamic-property.json", fullQualifiedName),
            fullQualifiedName + "_2",
            jsonToIndexMappingProperties(
                "/mappings-dynamic-property-properties.json", fullQualifiedName + "_2"));

    // when
    final var actual =
        VALIDATOR.validateIndexMappings(currentIndices, Set.of(indexMapping), Map.of());

    // then
    assertThat(actual).hasSize(1);
    assertThat(actual)
        .containsValue(
            Set.of(
                new IndexMappingProperty.Builder()
                    .name("foo")
                    .typeDefinition(Map.of("type", "keyword"))
                    .build()));
  }

  @Test
  void shouldTreatPurelyDynamicPropertyDifferenceAsUpToDate() throws IOException {
    // given
    final var index = createTestIndexDescriptor("index_name", "/mappings-dynamic-property.json");
    final var fullQualifiedName = index.getFullQualifiedName();
    // "world" only differs from the descriptor in its dynamic sub-properties, which is the only
    // difference here - once dynamic noise is filtered out, no real difference remains
    final var actualMapping =
        new IndexMapping.Builder()
            .indexName(fullQualifiedName)
            .properties(
                Set.of(
                    new IndexMappingProperty.Builder()
                        .name("hello")
                        .typeDefinition(Map.of("type", "text"))
                        .build(),
                    new IndexMappingProperty.Builder()
                        .name("world")
                        .typeDefinition(
                            Map.of(
                                "type",
                                "object",
                                "dynamic",
                                true,
                                "properties",
                                Map.of("header1", Map.of("type", "keyword"))))
                        .build()))
            .dynamic("strict")
            .build();
    final var currentIndices = Map.of(fullQualifiedName, actualMapping);

    // when
    final var difference = VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of());

    // then
    assertThat(difference).isEmpty();
  }

  @Test
  void shouldIgnoreARemovedIndexProperty() throws IOException {
    // given
    final var currentIndices =
        Map.of(
            "qualified_name",
            jsonToIndexMappingProperties("/mappings-added-property.json", "qualified_name"));

    // when
    final var index = createTestIndexDescriptor("index_name", "/mappings.json");

    // then
    final var difference = VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of());

    assertThat(difference).isEmpty();
  }

  @Test
  void shouldDetectChangedIndexMappingParameters() throws IOException {
    // given
    final var index =
        createTestIndexDescriptor("index_name", "/mappings-changed-property-invalid.json");
    final var currentIndices =
        Map.of(
            index.getFullQualifiedName(),
            jsonToIndexMappingProperties("/mappings.json", index.getFullQualifiedName()));

    // when
    // then
    assertThatThrownBy(
            () -> VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of()))
        .isInstanceOf(IndexSchemaValidationException.class)
        .hasMessageContaining(
            "Unsupported index changes have been introduced. Data migration is required.")
        .hasMessageContaining(index.getFullQualifiedName());
  }

  @Test
  void shouldCollectObjectPropertyWithAddedSubPropertyAsNewField() throws IOException {
    // given
    final var index =
        createTestIndexDescriptor("index_name", "/mappings-nested-object-added-property.json");
    final var currentIndices =
        Map.of(
            index.getFullQualifiedName(),
            jsonToIndexMappingProperties(
                "/mappings-nested-object.json", index.getFullQualifiedName()));

    // when
    final var difference = VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of());

    // then - the full new definition of the top-level property is collected, so that the put
    // mapping request merges the new sub-property into the existing object
    assertThat(difference).containsOnlyKeys(index);
    assertThat(difference.get(index))
        .containsExactly(
            new IndexMappingProperty.Builder()
                .name("content")
                .typeDefinition(
                    Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(
                            "name",
                            Map.of("type", "keyword"),
                            "handle",
                            Map.of("type", "object", "enabled", false),
                            "document",
                            Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("id", Map.of("type", "keyword"))))))
                .build());
  }

  @Test
  void shouldCollectObjectPropertyWithAddedDeeplyNestedSubPropertyAsNewField() throws IOException {
    // given
    final var index =
        createTestIndexDescriptor("index_name", "/mappings-nested-object-added-deep-property.json");
    final var currentIndices =
        Map.of(
            index.getFullQualifiedName(),
            jsonToIndexMappingProperties(
                "/mappings-nested-object.json", index.getFullQualifiedName()));

    // when
    final var difference = VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of());

    // then
    assertThat(difference).containsOnlyKeys(index);
    assertThat(difference.get(index))
        .extracting(IndexMappingProperty::name)
        .containsExactly("content");
  }

  @Test
  void shouldCollectTemplateObjectPropertyWithAddedSubPropertyAsNewField() throws IOException {
    // given
    final var indexTemplate =
        createTestTemplateDescriptor(
            "template_name", "/mappings-nested-object-added-property.json");
    final var currentMappings =
        Map.of(
            indexTemplate.getFullQualifiedName(),
            jsonToIndexMappingProperties(
                "/mappings-nested-object.json", indexTemplate.getFullQualifiedName()));
    final var templateMappings =
        Map.of(
            indexTemplate.getTemplateName(),
            jsonToIndexMappingProperties(
                "/mappings-nested-object.json", indexTemplate.getTemplateName()));

    // when
    final var difference =
        VALIDATOR.validateIndexMappings(currentMappings, Set.of(indexTemplate), templateMappings);

    // then - the backing index and the stored template agree on the single changed property
    assertThat(difference).containsOnlyKeys(indexTemplate);
    assertThat(difference.get(indexTemplate))
        .extracting(IndexMappingProperty::name)
        .containsExactly("content");
  }

  @Test
  void shouldDetectRetypedSubPropertyOfObjectProperty() throws IOException {
    // given - "content.name" changes from keyword to text next to an added sub-property
    final var index =
        createTestIndexDescriptor("index_name", "/mappings-nested-object-changed-type.json");
    final var currentIndices =
        Map.of(
            index.getFullQualifiedName(),
            jsonToIndexMappingProperties(
                "/mappings-nested-object.json", index.getFullQualifiedName()));

    // when
    // then
    assertThatThrownBy(
            () -> VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of()))
        .isInstanceOf(IndexSchemaValidationException.class)
        .hasMessageContaining(
            "Unsupported index changes have been introduced. Data migration is required.")
        .hasMessageContaining(index.getFullQualifiedName());
  }

  @Test
  void shouldDetectChangedParameterOfObjectPropertyWithAddedSubProperty() throws IOException {
    // given - the object itself gets "enabled": false next to an added sub-property
    final var index =
        createTestIndexDescriptor("index_name", "/mappings-nested-object-changed-parameter.json");
    final var currentIndices =
        Map.of(
            index.getFullQualifiedName(),
            jsonToIndexMappingProperties(
                "/mappings-nested-object.json", index.getFullQualifiedName()));

    // when
    // then
    assertThatThrownBy(
            () -> VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of()))
        .isInstanceOf(IndexSchemaValidationException.class)
        .hasMessageContaining(
            "Unsupported index changes have been introduced. Data migration is required.");
  }

  @Test
  void shouldDetectLeafSubPropertyThatGainsSubProperties() throws IOException {
    // given - "content.name" is a keyword in the existing mapping and cannot become an object
    final var index =
        createTestIndexDescriptor(
            "index_name", "/mappings-nested-object-leaf-added-sub-property.json");
    final var currentIndices =
        Map.of(
            index.getFullQualifiedName(),
            jsonToIndexMappingProperties(
                "/mappings-nested-object.json", index.getFullQualifiedName()));

    // when
    // then
    assertThatThrownBy(
            () -> VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of()))
        .isInstanceOf(IndexSchemaValidationException.class)
        .hasMessageContaining(
            "Unsupported index changes have been introduced. Data migration is required.");
  }

  @Test
  void shouldDetectRemovedSubPropertyOfObjectProperty() throws IOException {
    // given - unlike a removed top-level property, which is ignored, a removed sub-property is
    // kept strict because the put mapping request cannot remove it from the existing object
    final var index =
        createTestIndexDescriptor("index_name", "/mappings-nested-object-deleted-property.json");
    final var currentIndices =
        Map.of(
            index.getFullQualifiedName(),
            jsonToIndexMappingProperties(
                "/mappings-nested-object.json", index.getFullQualifiedName()));

    // when
    // then
    assertThatThrownBy(
            () -> VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of()))
        .isInstanceOf(IndexSchemaValidationException.class)
        .hasMessageContaining(
            "Unsupported index changes have been introduced. Data migration is required.");
  }

  @Test
  void shouldNameAllMatchingIndicesWhenSameUnsupportedChangeAffectsMultipleIndices()
      throws IOException {
    // given
    final var index =
        createTestIndexDescriptor("index_name", "/mappings-changed-property-invalid.json");
    final var fullQualifiedName = index.getFullQualifiedName();
    final var currentIndices =
        Map.of(
            fullQualifiedName,
            jsonToIndexMappingProperties("/mappings.json", fullQualifiedName),
            fullQualifiedName + "_2",
            jsonToIndexMappingProperties("/mappings.json", fullQualifiedName + "_2"));

    // when
    // then
    assertThatThrownBy(
            () -> VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of()))
        .isInstanceOf(IndexSchemaValidationException.class)
        .hasMessageContaining(
            "Unsupported index changes have been introduced. Data migration is required.")
        .hasMessageContaining(fullQualifiedName)
        .hasMessageContaining(fullQualifiedName + "_2");
  }

  @Test
  void shouldDetectIndexTemplateWithAddedProperty() throws IOException {
    // given
    final var indexTemplate =
        createTestTemplateDescriptor("template_name", "/mappings-added-property.json");
    final var currentMappings =
        Map.of(
            indexTemplate.getFullQualifiedName(),
            jsonToIndexMappingProperties("/mappings.json", indexTemplate.getFullQualifiedName()));

    // when
    final var difference =
        VALIDATOR.validateIndexMappings(currentMappings, Set.of(indexTemplate), Map.of());

    // then
    assertThat(difference)
        .containsExactly(
            entry(
                indexTemplate,
                Set.of(
                    new IndexMappingProperty.Builder()
                        .name("foo")
                        .typeDefinition(Map.of("type", "text"))
                        .build())));
  }

  @Test
  void shouldIgnoreARemovedTemplateProperty() throws IOException {
    // given
    final var currentMappings =
        Map.of("template_name", jsonToIndexMappingProperties("/mappings.json", "template_name"));

    // when
    final var indexTemplate =
        createTestTemplateDescriptor("template_name", "/mappings-deleted-property.json");

    // then
    final var difference =
        VALIDATOR.validateIndexMappings(currentMappings, Set.of(indexTemplate), Map.of());

    assertThat(difference).isEmpty();
  }

  @Test
  void shouldIgnoreOrderInLists() throws IOException {
    // given
    final var currentMappings =
        Map.of(
            "qualified_name",
            jsonToIndexMappingProperties("/mappings-with-list-1.json", "qualified_name"));

    // when
    final var index = createTestIndexDescriptor("index_name", "/mappings-with-list-2.json");

    // then
    final var difference =
        VALIDATOR.validateIndexMappings(currentMappings, Set.of(index), Map.of());

    assertThat(difference).isEmpty();
  }

  @Test
  void shouldIgnoreMetaProperty() throws IOException {
    // given
    final var mappings = jsonToIndexMappingProperties("/mappings.json", "qualified_name");

    // when
    final var index = createTestIndexDescriptor("qualified_name", "/mappings.json");

    final var currentMappings =
        Map.of(
            index.getFullQualifiedName(),
            new IndexMapping.Builder()
                .indexName(index.getFullQualifiedName())
                .properties(mappings.properties())
                .dynamic("strict")
                .metaProperties(Map.of("meta_key", "meta_value"))
                .build());
    // then
    final var difference =
        VALIDATOR.validateIndexMappings(currentMappings, Set.of(index), Map.of());

    assertThat(difference).isEmpty();
  }

  @Test
  void shouldDetectTemplateWithAddedPropertyWhenNoBackingIndexExists() throws IOException {
    // given - all indices of the template were dropped, only the template itself remains
    final var indexTemplate =
        createTestTemplateDescriptor("template_name", "/mappings-added-property.json");
    final var templateMappings =
        Map.of(
            indexTemplate.getTemplateName(),
            jsonToIndexMappingProperties("/mappings.json", indexTemplate.getTemplateName()));

    // when
    final var difference =
        VALIDATOR.validateIndexMappings(Map.of(), Set.of(indexTemplate), templateMappings);

    // then
    assertThat(difference)
        .containsExactly(
            entry(
                indexTemplate,
                Set.of(
                    new IndexMappingProperty.Builder()
                        .name("foo")
                        .typeDefinition(Map.of("type", "text"))
                        .build())));
  }

  @Test
  void shouldTreatUpToDateTemplateAsValidWhenNoBackingIndexExists() throws IOException {
    // given
    final var indexTemplate = createTestTemplateDescriptor("template_name", "/mappings.json");
    final var templateMappings =
        Map.of(
            indexTemplate.getTemplateName(),
            jsonToIndexMappingProperties("/mappings.json", indexTemplate.getTemplateName()));

    // when
    final var difference =
        VALIDATOR.validateIndexMappings(Map.of(), Set.of(indexTemplate), templateMappings);

    // then
    assertThat(difference).isEmpty();
  }

  @Test
  void shouldUpdateTemplateWithChangedPropertyTypeWhenNoBackingIndexExists() throws IOException {
    // given - a changed field type would be an unsupported change for an existing index (data
    // migration required), but there is no backing index/data here, so it must not be rejected
    final var indexTemplate =
        createTestTemplateDescriptor("template_name", "/mappings-changed-property-invalid.json");
    final var templateMappings =
        Map.of(
            indexTemplate.getTemplateName(),
            jsonToIndexMappingProperties("/mappings.json", indexTemplate.getTemplateName()));

    // when
    final var difference =
        VALIDATOR.validateIndexMappings(Map.of(), Set.of(indexTemplate), templateMappings);

    // then
    assertThat(difference).containsKey(indexTemplate);
  }

  @Test
  void shouldReplaceTemplateWithDeletedFieldWhenNoBackingIndexExists() {
    // given - the stored template has "bar", which the descriptor no longer defines; since there
    // is no backing index/data for this descriptor at all, it is safe to drop "bar"
    final var indexTemplate = createTestTemplateDescriptor("template_name", "/mappings.json");
    final var existingTemplateMapping =
        new IndexMapping.Builder()
            .indexName(indexTemplate.getTemplateName())
            .properties(
                Set.of(
                    new IndexMappingProperty.Builder()
                        .name("hello")
                        .typeDefinition(Map.of("type", "text"))
                        .build(),
                    new IndexMappingProperty.Builder()
                        .name("world")
                        .typeDefinition(Map.of("type", "keyword"))
                        .build(),
                    new IndexMappingProperty.Builder()
                        .name("bar")
                        .typeDefinition(Map.of("type", "keyword"))
                        .build()))
            .dynamic("strict")
            .build();
    final var templateMappings = Map.of(indexTemplate.getTemplateName(), existingTemplateMapping);

    // when
    final var difference =
        VALIDATOR.validateIndexMappings(Map.of(), Set.of(indexTemplate), templateMappings);

    // then
    assertThat(difference).containsKey(indexTemplate);
  }

  @Test
  void shouldIgnoreTemplateThatDoesNotExistEitherWhenNoBackingIndexExists() {
    // given - neither the index nor the template itself has been created yet
    final var indexTemplate = createTestTemplateDescriptor("template_name", "/mappings.json");

    // when
    final var difference =
        VALIDATOR.validateIndexMappings(Map.of(), Set.of(indexTemplate), Map.of());

    // then
    assertThat(difference).isEmpty();
  }

  @Test
  void shouldUpdateStaleTemplateEvenWhenBackingIndexIsUpToDate() throws IOException {
    // given - the backing index already matches the descriptor, but the template itself was never
    // refreshed. Retrying after a partial failure must still catch this.
    final var indexTemplate =
        createTestTemplateDescriptor("template_name", "/mappings-added-property.json");
    final var currentMappings =
        Map.of(
            indexTemplate.getFullQualifiedName(),
            jsonToIndexMappingProperties(
                "/mappings-added-property.json", indexTemplate.getFullQualifiedName()));
    final var templateMappings =
        Map.of(
            indexTemplate.getTemplateName(),
            jsonToIndexMappingProperties("/mappings.json", indexTemplate.getTemplateName()));

    // when
    final var difference =
        VALIDATOR.validateIndexMappings(currentMappings, Set.of(indexTemplate), templateMappings);

    // then
    assertThat(difference)
        .containsExactly(
            entry(
                indexTemplate,
                Set.of(
                    new IndexMappingProperty.Builder()
                        .name("foo")
                        .typeDefinition(Map.of("type", "text"))
                        .build())));
  }

  @Test
  void shouldCollectTheDocumentFieldsOfTheAgentHistoryMappingAsNewFields() throws IOException {
    // given - an agent history index created before the handle and the delivery of document
    // content and the argument documents of tool calls
    final var index =
        createTestIndexDescriptor(
            "agent_history", "/schema/elasticsearch/create/template/camunda-agent-history.json");
    final var currentIndices =
        Map.of(
            index.getFullQualifiedName(),
            jsonToIndexMappingProperties(
                "/mappings-agent-history-before-document-delivery.json",
                index.getFullQualifiedName()));

    // when
    final var difference = VALIDATOR.validateIndexMappings(currentIndices, Set.of(index), Map.of());

    // then - the three object properties that gained sub-properties are put as new fields
    assertThat(difference).containsOnlyKeys(index);
    assertThat(difference.get(index))
        .extracting(IndexMappingProperty::name)
        .containsExactlyInAnyOrder("content", "toolCalls", "systemPrompt");
  }

  @SuppressWarnings("unchecked")
  private IndexMapping jsonToIndexMappingProperties(
      final String mappingsFileName, final String indexName) throws IOException {
    final Map<String, Object> jsonMap =
        MAPPER.readValue(
            getClass().getResourceAsStream(mappingsFileName), new TypeReference<>() {});
    final var propertiesMap =
        ((Map<String, Map<String, Object>>) jsonMap.get("mappings")).get("properties");
    final Set<IndexMappingProperty> properties =
        propertiesMap.entrySet().stream()
            .map(IndexMappingProperty::createIndexMappingProperty)
            .collect(Collectors.toSet());
    return new IndexMapping.Builder()
        .indexName(indexName)
        .properties(properties)
        .dynamic("strict")
        .build();
  }
}
