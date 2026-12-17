/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.read.domain;

import io.camunda.search.sort.SortOptionsBuilders;
import io.camunda.search.sort.SortOrder;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * @param searchBefore whether the page seeks backwards from a {@code before} cursor. The seek has
 *     to walk away from the cursor, so the mapper renders its ORDER BY reversed (see {@code
 *     Commons.orderBy}) — otherwise LIMIT would cut the first rows of the whole filtered range
 *     instead of the rows adjacent to the cursor. The reader restores the display order afterwards.
 */
public record DbQueryPage(
    Integer size,
    @Nullable Integer from,
    @Nullable Integer maxTotalHits,
    @Nullable List<KeySetPagination> keySetPagination,
    boolean searchBefore) {

  public record KeySetPagination(List<KeySetPaginationFieldEntry> entries) {}

  public record KeySetPaginationFieldEntry(String fieldName, Operator operator, Object fieldValue) {

    public static Builder of(final String fieldName, final Object fieldValue) {
      return new Builder(fieldName, fieldValue);
    }

    public static KeySetPaginationFieldEntry equality(
        final String fieldName, final Object fieldValue) {
      final var operator = fieldValue == null ? Operator.IS_NULL : Operator.EQUALS;
      return new KeySetPaginationFieldEntry(fieldName, operator, fieldValue);
    }

    public static final class Builder {
      private final String fieldName;
      private final Object fieldValue;
      private @Nullable SortOrder order;
      private boolean isSearchAfter;
      private boolean alwaysSortNullsLast;

      private Builder(final String fieldName, final Object fieldValue) {
        this.fieldName = fieldName;
        this.fieldValue = fieldValue;
      }

      public Builder order(final SortOrder order) {
        this.order = order;
        return this;
      }

      public Builder isSearchAfter(final boolean isSearchAfter) {
        this.isSearchAfter = isSearchAfter;
        return this;
      }

      public Builder alwaysSortNullsLast(final boolean alwaysSortNullsLast) {
        this.alwaysSortNullsLast = alwaysSortNullsLast;
        return this;
      }

      public KeySetPaginationFieldEntry build() {
        // Paging backwards over a sort is paging forwards over the reversed sort — the same
        // equivalence the mapper's ORDER BY relies on (see Commons.orderBy). Flipping the order up
        // front leaves a single set of comparators to reason about, for both directions.
        final var seekOrder = isSearchAfter ? order : SortOptionsBuilders.reverseOrder(order);

        final Operator operator;
        if (fieldValue == null) {
          // A backward seek reverses NULL placement too. Tied NULLs advance via the next column.
          final boolean nullsLast =
              alwaysSortNullsLast ? isSearchAfter : seekOrder == SortOrder.DESC;
          operator = nullsLast ? Operator.NO_MATCH : Operator.IS_NOT_NULL;
        } else {
          operator = seekOrder == SortOrder.ASC ? Operator.GREATER : Operator.LOWER;
        }
        return new KeySetPaginationFieldEntry(fieldName, operator, fieldValue);
      }
    }
  }

  public enum Operator {
    IS_NULL("IS NULL"),
    IS_NOT_NULL("IS NOT NULL"),
    GREATER(">"),
    LOWER("<"),
    EQUALS("="),
    // marks an OR-group that can never match (e.g. nothing sorts beyond a boundary NULL); such
    // groups are dropped before rendering SQL and never reach the mapper
    NO_MATCH("");

    private final String symbol;

    Operator(final String symbol) {
      this.symbol = symbol;
    }
  }
}
