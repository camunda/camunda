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

  private static final String ANALYSIS_SETTINGS = "/settings/index/analysis";

  // the keys under which a mapping nests fields: object fields and multi-fields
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
            previousIndex ->
                indexChanges(
                    previousIndex.getKey(),
                    previousIndex.getValue(),
                    currentIndices.get(previousIndex.getKey())))
        .toList();
  }

  private static Stream<String> indexChanges(
      final String indexName, final JsonNode previous, final JsonNode current) {
    if (current == null) {
      return Stream.of(indexName + " removed, renamed or its version part changed");
    }
    return Stream.concat(
        mappingChanges(
            indexName + "/mappings", previous.path("mappings"), current.path("mappings")),
        valueChanges(
            indexName + ANALYSIS_SETTINGS,
            previous.at(ANALYSIS_SETTINGS),
            current.at(ANALYSIS_SETTINGS)));
  }

  /** A mapping holds its fields under "properties", next to settings such as "dynamic". */
  private static Stream<String> mappingChanges(
      final String path, final JsonNode previous, final JsonNode current) {
    return fieldNames(previous)
        .flatMap(
            name ->
                name.equals("properties")
                    ? fieldsChanges(path + "/" + name, previous.path(name), current.path(name))
                    : valueChanges(path + "/" + name, previous.path(name), current.path(name)));
  }

  private static Stream<String> fieldsChanges(
      final String path, final JsonNode previousFields, final JsonNode currentFields) {
    return fieldNames(previousFields)
        .flatMap(
            name ->
                fieldChanges(
                    path + "/" + name, previousFields.path(name), currentFields.path(name)));
  }

  /** A field may not gain parameters, but its object fields and multi-fields may gain fields. */
  private static Stream<String> fieldChanges(
      final String path, final JsonNode previous, final JsonNode current) {
    if (current.isMissingNode()) {
      return Stream.of("removed " + path);
    }
    return Stream.concat(
        addedParameters(path, previous, current),
        fieldNames(previous)
            .flatMap(
                name ->
                    FIELD_CONTAINERS.contains(name)
                        ? fieldsChanges(path + "/" + name, previous.path(name), current.path(name))
                        : valueChanges(
                            path + "/" + name, previous.path(name), current.path(name))));
  }

  private static Stream<String> addedParameters(
      final String path, final JsonNode previous, final JsonNode current) {
    return fieldNames(current)
        .filter(name -> !previous.has(name) && !FIELD_CONTAINERS.contains(name))
        .map(name -> "added parameter %s/%s to an existing field".formatted(path, name));
  }

  /** Every value the previous schema set must still be there, unchanged. */
  private static Stream<String> valueChanges(
      final String path, final JsonNode previous, final JsonNode current) {
    if (previous.isMissingNode()) {
      return Stream.empty();
    }
    if (current.isMissingNode()) {
      return Stream.of("removed " + path);
    }
    if (previous.isObject() && current.isObject()) {
      return fieldNames(previous)
          .flatMap(
              name -> valueChanges(path + "/" + name, previous.path(name), current.path(name)));
    }
    return previous.equals(current)
        ? Stream.empty()
        : Stream.of("changed %s from %s to %s".formatted(path, previous, current));
  }

  private static Stream<String> fieldNames(final JsonNode node) {
    return Streams.stream(node.fieldNames());
  }
}
