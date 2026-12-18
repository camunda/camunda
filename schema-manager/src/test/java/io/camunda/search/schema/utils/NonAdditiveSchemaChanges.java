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
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Finds the changes between two schemas that a version running on the previous schema can't handle:
 * anything but new indices, fields and settings.
 *
 * <p>Each index is flattened into its leaf values by path, e.g. {@code
 * index/mappings/properties/key/type = "long"}. Every previous leaf must still be there, unchanged.
 * A new leaf is only allowed if it doesn't belong to an existing field: a new parameter changes how
 * the field behaves for the previous version, e.g. {@code "index": false} makes it unsearchable.
 */
public final class NonAdditiveSchemaChanges {

  /** The parts of an index that the previous version relies on. */
  private static final List<String> COMPARED_PARTS =
      List.of("/mappings", "/settings/index/analysis");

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
            .filter(
                path ->
                    owningField(path).filter(field -> existed(field, previousLeaves)).isPresent())
            .map(path -> "added parameter %s to an existing field".formatted(path));

    return Stream.concat(removedOrChanged, addedParameters);
  }

  private static Map<String, JsonNode> leaves(final String indexName, final JsonNode index) {
    final var leaves = new LinkedHashMap<String, JsonNode>();
    COMPARED_PARTS.forEach(part -> collectLeaves(indexName + part, index.at(part), leaves));
    return leaves;
  }

  private static void collectLeaves(
      final String path, final JsonNode node, final Map<String, JsonNode> leaves) {
    if (node.isObject()) {
      node.fields()
          .forEachRemaining(
              child -> collectLeaves(path + "/" + child.getKey(), child.getValue(), leaves));
    } else if (!node.isMissingNode()) {
      leaves.put(path, node);
    }
  }

  /** The field a leaf belongs to: its path up to the name after the last "properties"/"fields". */
  private static Optional<String> owningField(final String path) {
    final var segments = path.split("/");
    var fieldEnd = -1;
    for (var i = 1; i < segments.length - 1; i++) {
      if (FIELD_CONTAINERS.contains(segments[i])) {
        fieldEnd = ++i;
      }
    }
    return fieldEnd < 0
        ? Optional.empty()
        : Optional.of(String.join("/", Arrays.copyOfRange(segments, 0, fieldEnd + 1)));
  }

  private static boolean existed(final String field, final Map<String, JsonNode> previousLeaves) {
    return previousLeaves.keySet().stream().anyMatch(path -> path.startsWith(field + "/"));
  }
}
