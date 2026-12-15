/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.schema.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.common.collect.Streams;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Finds the changes between two schemas that a version running on the previous schema can't handle:
 * anything but new indices, fields and settings.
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
    return COMPARED_PARTS.stream()
        .filter(part -> !previous.at(part).isMissingNode())
        .flatMap(part -> changes(indexName + part, previous.at(part), current.at(part)));
  }

  /** Every value the previous schema set must still be there, unchanged. */
  private static Stream<String> changes(
      final String path, final JsonNode previous, final JsonNode current) {
    if (current.isMissingNode()) {
      return Stream.of("removed " + path);
    }
    if (!previous.isObject() || !current.isObject()) {
      return previous.equals(current)
          ? Stream.empty()
          : Stream.of("changed %s from %s to %s".formatted(path, previous, current));
    }
    return keys(previous)
        .flatMap(
            key ->
                FIELD_CONTAINERS.contains(key)
                    ? fieldsChanges(path + "/" + key, previous.path(key), current.path(key))
                    : changes(path + "/" + key, previous.path(key), current.path(key)));
  }

  /** Every field must still be there, without new parameters, but may gain nested fields. */
  private static Stream<String> fieldsChanges(
      final String path, final JsonNode previousFields, final JsonNode currentFields) {
    return keys(previousFields)
        .flatMap(
            field -> {
              final var fieldPath = path + "/" + field;
              final var previous = previousFields.path(field);
              final var current = currentFields.path(field);
              return Stream.concat(
                  addedParameters(fieldPath, previous, current),
                  changes(fieldPath, previous, current));
            });
  }

  private static Stream<String> addedParameters(
      final String path, final JsonNode previous, final JsonNode current) {
    return keys(current)
        .filter(key -> !previous.has(key) && !FIELD_CONTAINERS.contains(key))
        .map(key -> "added parameter %s/%s to an existing field".formatted(path, key));
  }

  private static Stream<String> keys(final JsonNode node) {
    return Streams.stream(node.fieldNames());
  }
}
