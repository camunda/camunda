/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.schema.utils;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Finds the changes between two schemas that a version running on the previous schema can't handle:
 * anything but new indices, fields and settings.
 *
 * <p>Each index is flattened into its leaf values by path, e.g. {@code
 * index/mappings/properties/key/type = "long"}. Every previous leaf must still be there, unchanged.
 * A new leaf is only allowed in a new definition: a field, an analyzer, tokenizer or filter, or an
 * alias. A new parameter changes how an existing definition behaves for the previous version, e.g.
 * {@code "index": false} makes a field unsearchable, and {@code "_source": {"enabled": false}} on
 * the mappings drops the documents it reads.
 */
public final class NonAdditiveSchemaChanges {

  private static final String ANALYSIS = "/settings/index/analysis";

  /**
   * The parts of an index that the previous version relies on, with the depth of the definitions
   * they hold: the mappings are one definition, besides their fields; analysis holds {@code
   * <kind>/<name>}; aliases hold {@code <name>}.
   */
  private static final List<Part> COMPARED_PARTS =
      List.of(
          new Part("/mappings", 0, true),
          new Part(ANALYSIS, 2, false),
          new Part("/aliases", 1, false));

  /**
   * Definitions that exist without being declared: a {@code default} analyzer replaces the one that
   * existing text fields use.
   */
  private static final Set<String> BUILT_IN_DEFINITIONS =
      Set.of(
          ANALYSIS + "/analyzer/default",
          ANALYSIS + "/analyzer/default_search",
          ANALYSIS + "/analyzer/default_search_quoted");

  /**
   * The parameters that refer to an analysis definition by name, with the kind they refer to. A
   * definition that the previous schema refers to exists already, even if it wasn't declared:
   * declaring it replaces the built-in one, e.g. a {@code lowercase} filter.
   */
  private static final Map<String, String> ANALYSIS_REFERENCES =
      Map.of(
          "analyzer", "analyzer",
          "search_analyzer", "analyzer",
          "search_quote_analyzer", "analyzer",
          "normalizer", "normalizer",
          "tokenizer", "tokenizer",
          "filter", "filter",
          "char_filter", "char_filter");

  /** The keys under which fields are nested: object fields and multi-fields. */
  private static final Set<String> FIELD_CONTAINERS = Set.of("properties", "fields");

  private NonAdditiveSchemaChanges() {}

  /**
   * @param previousIndices the indices of the previous schema, by name
   * @param currentIndices the indices of the current schema, by the same names
   * @return a description of every non-additive change
   */
  public static List<String> between(
      final Map<String, JsonNode> previousIndices, final Map<String, JsonNode> currentIndices) {
    return previousIndices.entrySet().stream()
        .flatMap(
            index ->
                indexChanges(index.getKey(), index.getValue(), currentIndices.get(index.getKey())))
        .toList();
  }

  private static Stream<String> indexChanges(
      final String indexName, final JsonNode previous, final JsonNode current) {
    if (current == null) {
      return Stream.of(indexName + " removed, renamed or its version part changed");
    }
    final var previousLeaves = leaves(indexName, previous);
    final var currentLeaves = leaves(indexName, current);

    final var removedOrChanged =
        previousLeaves.entrySet().stream()
            .filter(leaf -> !leaf.getValue().equals(currentLeaves.get(leaf.getKey())))
            .filter(leaf -> !(leaf.getValue().isObject() && existed(leaf.getKey(), currentLeaves)))
            .map(
                leaf ->
                    currentLeaves.containsKey(leaf.getKey())
                        ? "changed %s from %s to %s"
                            .formatted(
                                leaf.getKey(), leaf.getValue(), currentLeaves.get(leaf.getKey()))
                        : "removed " + leaf.getKey());

    final var addedParameters =
        currentLeaves.keySet().stream()
            .filter(path -> !previousLeaves.containsKey(path))
            .filter(path -> existed(definition(path), previousLeaves))
            .map(path -> "added parameter %s to existing %s".formatted(path, definition(path)));

    return Stream.concat(removedOrChanged, addedParameters);
  }

  private static Map<String, JsonNode> leaves(final String indexName, final JsonNode index) {
    final var leaves = new LinkedHashMap<String, JsonNode>();
    COMPARED_PARTS.forEach(
        part -> collectLeaves(indexName + part.path(), index.at(part.path()), leaves));
    return leaves;
  }

  private static void collectLeaves(
      final String path, final JsonNode node, final Map<String, JsonNode> leaves) {
    if (node.isObject() && !node.isEmpty()) {
      node.fields()
          .forEachRemaining(
              child -> collectLeaves(path + "/" + child.getKey(), child.getValue(), leaves));
    } else if (!node.isMissingNode()) {
      leaves.put(path, node);
    }
  }

  /**
   * The definition a leaf belongs to: the field after the last "properties"/"fields" of the
   * mappings, otherwise the definition of its part.
   */
  private static String definition(final String path) {
    final var segments = path.split("/");
    final var part =
        COMPARED_PARTS.stream()
            .filter(p -> path.startsWith(segments[0] + p.path() + "/"))
            .findFirst()
            .orElseThrow();
    var end = part.path().split("/").length - 1 + part.definitionDepth();
    if (part.nestsFields()) {
      for (var i = end + 1; i < segments.length - 1; i++) {
        if (FIELD_CONTAINERS.contains(segments[i])) {
          end = ++i;
        }
      }
    }
    return String.join("/", Arrays.copyOfRange(segments, 0, end + 1));
  }

  private static boolean existed(final String definition, final Map<String, JsonNode> leaves) {
    return BUILT_IN_DEFINITIONS.contains(definition.substring(definition.indexOf('/')))
        || referenced(definition, leaves)
        || leaves.keySet().stream()
            .anyMatch(path -> path.equals(definition) || path.startsWith(definition + "/"));
  }

  private static boolean referenced(final String definition, final Map<String, JsonNode> leaves) {
    if (!definition.substring(definition.indexOf('/')).startsWith(ANALYSIS + "/")) {
      return false;
    }
    final var segments = definition.split("/");
    final var kind = segments[segments.length - 2];
    final var name = segments[segments.length - 1];
    return leaves.entrySet().stream()
        .filter(
            leaf ->
                kind.equals(
                    ANALYSIS_REFERENCES.get(
                        leaf.getKey().substring(leaf.getKey().lastIndexOf('/') + 1))))
        .anyMatch(leaf -> refersTo(leaf.getValue(), name));
  }

  private static boolean refersTo(final JsonNode reference, final String name) {
    if (reference.isArray()) {
      for (final var element : reference) {
        if (element.asText().equals(name)) {
          return true;
        }
      }
      return false;
    }
    return reference.asText().equals(name);
  }

  private record Part(String path, int definitionDepth, boolean nestsFields) {}
}
