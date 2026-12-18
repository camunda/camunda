/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.util;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A class that represents a fairly simple form of search query.
 *
 * <p>Typically used when we want to find documents that have a known set of key values, but where
 * there might be multiple options for the fields those keys are part of
 *
 * @param keysByField a map of fields -> ids used to form the basic query
 * @param inclusionFilters extra filters that must be applied
 * @param exclusionFilters filter to exclude results
 * @param excludedKeysByField a map of fields -> ids; results matching any of them are excluded
 */
public record FilterByKeysQuery<T>(
    Map<String, List<T>> keysByField,
    Map<String, List<String>> inclusionFilters,
    Map<String, List<String>> exclusionFilters,
    Map<String, List<T>> excludedKeysByField) {

  private FilterByKeysQuery(final Map<String, List<T>> keysByField) {
    this(keysByField, Map.of(), Map.of(), Map.of());
  }

  private FilterByKeysQuery(final String keyFieldName, final List<T> keyValues) {
    this(Map.of(keyFieldName, keyValues));
  }

  public static <T> FilterByKeysQuery<T> empty() {
    return new FilterByKeysQuery<>(Map.of());
  }

  public static <T> FilterByKeysQuery<T> of(final Map<String, List<T>> keysByField) {
    return new FilterByKeysQuery<>(keysByField);
  }

  public static <T> FilterByKeysQuery<T> of(final String keyFieldName, final List<T> keyValues) {
    return new FilterByKeysQuery<>(keyFieldName, keyValues);
  }

  /**
   * @return true if there are no key values to match on, meaning a query built from this filter
   *     would select documents by the inclusion and exclusion filters alone
   */
  public boolean isEmpty() {
    return keysByField.values().stream().allMatch(List::isEmpty);
  }

  public FilterByKeysQuery<T> inclusion(final String fieldName, final String fieldValue) {
    return inclusions(Map.of(fieldName, List.of(fieldValue)));
  }

  public FilterByKeysQuery<T> inclusions(final Map<String, List<String>> inclusionFilters) {
    return new FilterByKeysQuery<>(
        keysByField,
        addToMap(this.inclusionFilters, inclusionFilters),
        exclusionFilters,
        excludedKeysByField);
  }

  public FilterByKeysQuery<T> exclusion(final String fieldName, final String fieldValue) {
    return exclusions(Map.of(fieldName, List.of(fieldValue)));
  }

  public FilterByKeysQuery<T> exclusions(final Map<String, List<String>> exclusionFilters) {
    return new FilterByKeysQuery<>(
        keysByField,
        inclusionFilters,
        addToMap(this.exclusionFilters, exclusionFilters),
        excludedKeysByField);
  }

  public FilterByKeysQuery<T> excludingKeys(final String fieldName, final List<T> keys) {
    return new FilterByKeysQuery<>(
        keysByField,
        inclusionFilters,
        exclusionFilters,
        addToMap(excludedKeysByField, Map.of(fieldName, keys)));
  }

  private static <V> Map<String, V> addToMap(
      final Map<String, V> existing, final Map<String, V> extra) {
    final var newMap = new HashMap<>(existing);
    newMap.putAll(extra);
    return newMap;
  }
}
