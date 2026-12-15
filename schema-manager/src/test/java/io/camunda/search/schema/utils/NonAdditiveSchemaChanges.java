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
        .flatMap(part -> valueChanges(indexName + part, previous.at(part), current.at(part)));
  }

  /**
   * Compares a value the previous schema set, such as a mapping setting, a field parameter or an
   * analysis setting. The previous version relies on it, so it must still be there, unchanged.
   *
   * <p>Example: {@code "dynamic": "strict"} becoming {@code "dynamic": "true"} is reported, while a
   * new key next to it is not.
   */
  private static Stream<String> valueChanges(
      final String path, final JsonNode previous, final JsonNode current) {
    if (current.isMissingNode()) {
      return Stream.of("removed " + path);
    }
    if (previous.isObject() && current.isObject()) {
      return keys(previous).flatMap(key -> childChanges(path + "/" + key, key, previous, current));
    }
    if (!previous.equals(current)) {
      return Stream.of("changed %s from %s to %s".formatted(path, previous, current));
    }
    return Stream.empty();
  }

  /**
   * Compares one key of an object. Most keys hold a value, but "properties" and "fields" hold
   * fields, which have their own rules.
   */
  private static Stream<String> childChanges(
      final String path, final String key, final JsonNode previous, final JsonNode current) {
    if (FIELD_CONTAINERS.contains(key)) {
      return fieldChanges(path, previous.path(key), current.path(key));
    }
    return valueChanges(path, previous.path(key), current.path(key));
  }

  /**
   * Compares the fields under a "properties" or "fields" key. Every previous field must still be
   * there with the same parameters, and without new ones: a new parameter changes how the field
   * behaves for the previous version, e.g. {@code "index": false} makes it unsearchable. New fields
   * are fine, also nested ones.
   *
   * <p>Example: {@code "key": {"type": "long"}} becoming {@code "key": {"type": "long", "index":
   * false}} is reported as an added parameter.
   */
  private static Stream<String> fieldChanges(
      final String path, final JsonNode previousFields, final JsonNode currentFields) {
    return keys(previousFields)
        .flatMap(
            field -> {
              final var fieldPath = path + "/" + field;
              final var previousField = previousFields.path(field);
              final var currentField = currentFields.path(field);
              return Stream.concat(
                  addedParameters(fieldPath, previousField, currentField),
                  valueChanges(fieldPath, previousField, currentField));
            });
  }

  /** The parameters the current field has and the previous one didn't, apart from new fields. */
  private static Stream<String> addedParameters(
      final String path, final JsonNode previousField, final JsonNode currentField) {
    return keys(currentField)
        .filter(key -> !previousField.has(key) && !FIELD_CONTAINERS.contains(key))
        .map(key -> "added parameter %s/%s to an existing field".formatted(path, key));
  }

  private static Stream<String> keys(final JsonNode node) {
    return Streams.stream(node.fieldNames());
  }
}
