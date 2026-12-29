/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.service;

import static io.camunda.search.query.SearchQueryBuilders.variableSearchQuery;

import io.camunda.search.entities.VariableEntity;
import io.camunda.search.page.SearchQueryPage;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.query.VariableQuery;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * The variables visible from an element instance: those of its own scope and of every enclosing
 * scope (sub-processes, the process instance), one per name, the innermost scope winning.
 */
@NullMarked
final class EffectiveVariables {

  private EffectiveVariables() {}

  /**
   * The scope keys of a tree path such as {@code 1/2/3}, ordered from the outermost to the
   * innermost scope, or an empty list when there is no tree path.
   */
  static List<Long> scopeKeys(final @Nullable String treePath) {
    return treePath != null
        ? Arrays.stream(treePath.split("/")).map(Long::valueOf).toList()
        : Collections.emptyList();
  }

  /**
   * Searches the effective variables of the given scopes.
   *
   * @param scopeKeys the scopes, ordered from the outermost to the innermost
   * @param variableQuery the caller's filter, sort and offset page
   * @param search runs a variable query against the secondary storage
   */
  static SearchQueryResult<VariableEntity> search(
      final List<Long> scopeKeys,
      final VariableQuery variableQuery,
      final Function<VariableQuery, SearchQueryResult<VariableEntity>> search) {

    // Early exit: with at most one scope there is no hierarchy and no deduplication is needed, so
    // the store can page the result. Cursors are still stripped, since this search does not
    // support cursor-based pagination (in the general case, we perform in-memory deduplication).
    if (scopeKeys.size() <= 1) {
      final var result =
          search.apply(
              variableSearchQuery(
                  q ->
                      q.filter(f -> f.copyFrom(variableQuery.filter()).scopeKeys(scopeKeys))
                          .sort(variableQuery.sort())
                          .page(variableQuery.page())));
      return new SearchQueryResult<>(
          result.total(), result.hasMoreTotalItems(), result.items(), null, null);
    }

    final var allVariables =
        search.apply(
            variableSearchQuery(
                q ->
                    q.filter(f -> f.copyFrom(variableQuery.filter()).scopeKeys(scopeKeys))
                        .sort(variableQuery.sort())
                        .unlimited()));

    // Deduplicate variables by name, keeping the one from the innermost scope.
    // Since this is a sorted result set by the user's criteria, we iterate through
    // it in order and use a LinkedHashMap to preserve that order while deduplicating.
    final List<VariableEntity> dedupedVariables =
        deduplicateByScope(allVariables.items(), scopeKeys);

    // Apply offset-based pagination to the deduplicated and sorted result.
    // Cursor-based pagination (after/before) is not supported because deduplication and sorting
    // are performed in-memory after fetching from the search backend.
    final var page = variableQuery.page();
    final int size = page.size() != null ? page.size() : SearchQueryPage.DEFAULT_SIZE;
    final int total = dedupedVariables.size();
    final int from = page.from() != null ? page.from() : 0;
    final int end = (int) Math.min((long) from + size, total);
    final List<VariableEntity> pageItems =
        from < total ? new ArrayList<>(dedupedVariables.subList(from, end)) : List.of();

    return new SearchQueryResult<>(total, false, pageItems, null, null);
  }

  /**
   * Deduplicates variables by name, keeping the variable from the innermost scope (the last one in
   * {@code scopeKeys}). The variables list is already sorted according to the user's criteria. We
   * iterate through them in order, and for each variable name, we keep the one from the closest
   * scope. If a variable from a closer scope is encountered later, we replace the previous one and
   * move it to the end of the LinkedHashMap, preserving the relative order while ensuring innermost
   * scope wins.
   */
  static List<VariableEntity> deduplicateByScope(
      final List<VariableEntity> variables, final List<Long> scopeKeys) {

    // Create a map from scope key to its depth (distance from root).
    // Higher depth = closer to innermost.
    final Map<Long, Integer> scopeDepth = new HashMap<>();
    for (int i = 0; i < scopeKeys.size(); i++) {
      scopeDepth.put(scopeKeys.get(i), i);
    }

    // Iterate through sorted variables and deduplicate by name,
    // keeping the one from the closest scope (highest depth).
    final var dedupedMap = new LinkedHashMap<String, VariableEntity>();

    for (final VariableEntity variable : variables) {
      final int currentDepth = scopeDepth.getOrDefault(variable.scopeKey(), -1);
      final var existing = dedupedMap.get(variable.name());

      if (existing == null) {
        // First time seeing this variable name, add it
        dedupedMap.put(variable.name(), variable);
      } else {
        final int existingDepth = scopeDepth.getOrDefault(existing.scopeKey(), -1);
        if (currentDepth > existingDepth) {
          // This variable is from a closer scope, replace the existing one and put it to the end of
          // the LinkedHashMap.
          dedupedMap.putLast(variable.name(), variable);
        }
        // else: existing variable is from a closer or equal scope, keep it
      }
    }

    return new ArrayList<>(dedupedMap.values());
  }
}
