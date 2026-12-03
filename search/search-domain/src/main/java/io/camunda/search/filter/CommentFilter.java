/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.filter;

import static io.camunda.util.CollectionUtil.addValuesToList;
import static io.camunda.util.CollectionUtil.collectValues;

import io.camunda.util.FilterUtil;
import io.camunda.util.ObjectBuilder;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

public record CommentFilter(
    List<Operation<Long>> commentKeyOperations,
    List<Operation<Long>> processInstanceKeyOperations,
    List<Operation<String>> creatorIdOperations,
    List<Operation<OffsetDateTime>> creationDateOperations)
    implements FilterBase {

  public static CommentFilter of(
      final Function<CommentFilter.Builder, ObjectBuilder<CommentFilter>> fn) {
    return FilterBuilders.comment(fn);
  }

  public Builder toBuilder() {
    return new Builder()
        .commentKeyOperations(commentKeyOperations)
        .processInstanceKeyOperations(processInstanceKeyOperations)
        .creatorIdOperations(creatorIdOperations)
        .creationDateOperations(creationDateOperations);
  }

  public static final class Builder implements ObjectBuilder<CommentFilter> {

    private List<Operation<Long>> commentKeyOperations;
    private List<Operation<Long>> processInstanceKeyOperations;
    private List<Operation<String>> creatorIdOperations;
    private List<Operation<OffsetDateTime>> creationDateOperations;

    public Builder commentKeyOperations(final List<Operation<Long>> operations) {
      commentKeyOperations = addValuesToList(commentKeyOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder commentKeyOperations(
        final Operation<Long> operation, final Operation<Long>... operations) {
      return commentKeyOperations(collectValues(operation, operations));
    }

    public Builder commentKeys(final Long value, final Long... values) {
      return commentKeyOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    public Builder processInstanceKeyOperations(final List<Operation<Long>> operations) {
      processInstanceKeyOperations = addValuesToList(processInstanceKeyOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder processInstanceKeyOperations(
        final Operation<Long> operation, final Operation<Long>... operations) {
      return processInstanceKeyOperations(collectValues(operation, operations));
    }

    public Builder processInstanceKeys(final Long value, final Long... values) {
      return processInstanceKeyOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    public Builder creatorIdOperations(final List<Operation<String>> operations) {
      creatorIdOperations = addValuesToList(creatorIdOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder creatorIdOperations(
        final Operation<String> operation, final Operation<String>... operations) {
      return creatorIdOperations(collectValues(operation, operations));
    }

    public Builder creatorIds(final String value, final String... values) {
      return creatorIdOperations(FilterUtil.mapDefaultToOperation(value, values));
    }

    public Builder creationDateOperations(final List<Operation<OffsetDateTime>> operations) {
      creationDateOperations = addValuesToList(creationDateOperations, operations);
      return this;
    }

    @SafeVarargs
    public final Builder creationDateOperations(
        final Operation<OffsetDateTime> operation, final Operation<OffsetDateTime>... operations) {
      return creationDateOperations(collectValues(operation, operations));
    }

    @Override
    public CommentFilter build() {
      return new CommentFilter(
          Objects.requireNonNullElse(commentKeyOperations, Collections.emptyList()),
          Objects.requireNonNullElse(processInstanceKeyOperations, Collections.emptyList()),
          Objects.requireNonNullElse(creatorIdOperations, Collections.emptyList()),
          Objects.requireNonNullElse(creationDateOperations, Collections.emptyList()));
    }
  }
}
