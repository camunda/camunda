/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.domain;

import static java.util.Objects.requireNonNull;

import io.camunda.db.rdbms.write.util.TruncateUtil;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import io.camunda.util.ObjectBuilder;
import java.time.OffsetDateTime;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * One row of the {@code VARIABLE_HISTORY} table: a single change of a variable.
 *
 * @param variableHistoryItemKey the primary key, built with {@code Protocol.encodePartitionId}
 * @param value the value, or its preview when {@code isPreview} is true
 * @param fullValue the whole value, set only when {@code value} is a preview
 */
@NullMarked
public record VariableHistoryDbModel(
    long variableHistoryItemKey,
    long variableKey,
    String name,
    String value,
    @Nullable String fullValue,
    boolean isPreview,
    long scopeKey,
    long processInstanceKey,
    @Nullable Long rootProcessInstanceKey,
    @Nullable Integer storageOrdinal,
    long processDefinitionKey,
    String processDefinitionId,
    String tenantId,
    OffsetDateTime timestamp,
    VariableHistoryItemOperationType operationType,
    VariableHistoryItemVariableOperationType variableOperationType,
    @Nullable Long elementInstanceKey,
    @Nullable String elementId,
    VariableHistoryItemActorType actorType,
    @Nullable String actorId,
    @Nullable String agentElementId,
    @Nullable Integer itemIndex)
    implements DbModel<VariableHistoryDbModel> {

  @Override
  public VariableHistoryDbModel copy(
      final Function<ObjectBuilder<VariableHistoryDbModel>, ObjectBuilder<VariableHistoryDbModel>>
          copyFunction) {
    return copyFunction.apply(toBuilder()).build();
  }

  public Builder toBuilder() {
    return new Builder()
        .variableHistoryItemKey(variableHistoryItemKey)
        .variableKey(variableKey)
        .name(name)
        .value(value)
        .fullValue(fullValue)
        .isPreview(isPreview)
        .scopeKey(scopeKey)
        .processInstanceKey(processInstanceKey)
        .rootProcessInstanceKey(rootProcessInstanceKey)
        .storageOrdinal(storageOrdinal)
        .processDefinitionKey(processDefinitionKey)
        .processDefinitionId(processDefinitionId)
        .tenantId(tenantId)
        .timestamp(timestamp)
        .operationType(operationType)
        .variableOperationType(variableOperationType)
        .elementInstanceKey(elementInstanceKey)
        .elementId(elementId)
        .actorType(actorType)
        .actorId(actorId)
        .agentElementId(agentElementId)
        .itemIndex(itemIndex);
  }

  /**
   * Cuts the value to the size and byte limit of the database vendor. The whole value moves to
   * {@code fullValue} and {@code isPreview} is set when something was cut. The cut never splits a
   * surrogate pair. Cutting an already cut model with the same limits changes nothing.
   *
   * @param sizeLimit the maximum number of characters of the value
   * @param byteLimit the maximum number of bytes of the value, or null for no byte limit
   */
  public VariableHistoryDbModel truncateValue(
      final int sizeLimit, final @Nullable Integer byteLimit) {
    final var wholeValue = fullValue != null ? fullValue : value;
    final var cutValue =
        withoutSplitSurrogatePair(
            TruncateUtil.truncateValue(wholeValue, sizeLimit, byteLimit), wholeValue);

    if (cutValue.length() < wholeValue.length()) {
      return toBuilder().value(cutValue).fullValue(wholeValue).isPreview(true).build();
    }
    return toBuilder().value(wholeValue).fullValue(null).isPreview(false).build();
  }

  /** Drops the last char of the cut when it is the first half of a pair that the cut separated. */
  private static String withoutSplitSurrogatePair(final String cutValue, final String wholeValue) {
    final int end = cutValue.length();
    if (end > 0
        && end < wholeValue.length()
        && Character.isHighSurrogate(cutValue.charAt(end - 1))
        && Character.isLowSurrogate(wholeValue.charAt(end))) {
      return cutValue.substring(0, end - 1);
    }
    return cutValue;
  }

  public static class Builder implements ObjectBuilder<VariableHistoryDbModel> {

    private @Nullable Long variableHistoryItemKey;
    private @Nullable Long variableKey;
    private @Nullable String name;
    private @Nullable String value;
    private @Nullable String fullValue;
    private boolean isPreview;
    private @Nullable Long scopeKey;
    private @Nullable Long processInstanceKey;
    private @Nullable Long rootProcessInstanceKey;
    private @Nullable Integer storageOrdinal;
    private @Nullable Long processDefinitionKey;
    private @Nullable String processDefinitionId;
    private @Nullable String tenantId;
    private @Nullable OffsetDateTime timestamp;
    private @Nullable VariableHistoryItemOperationType operationType;
    private @Nullable VariableHistoryItemVariableOperationType variableOperationType;
    private @Nullable Long elementInstanceKey;
    private @Nullable String elementId;
    private @Nullable VariableHistoryItemActorType actorType;
    private @Nullable String actorId;
    private @Nullable String agentElementId;
    private @Nullable Integer itemIndex;

    public Builder() {}

    public Builder variableHistoryItemKey(final long variableHistoryItemKey) {
      this.variableHistoryItemKey = variableHistoryItemKey;
      return this;
    }

    public Builder variableKey(final long variableKey) {
      this.variableKey = variableKey;
      return this;
    }

    public Builder name(final String name) {
      this.name = name;
      return this;
    }

    public Builder value(final String value) {
      this.value = value;
      return this;
    }

    public Builder fullValue(final @Nullable String fullValue) {
      this.fullValue = fullValue;
      return this;
    }

    public Builder isPreview(final boolean isPreview) {
      this.isPreview = isPreview;
      return this;
    }

    public Builder scopeKey(final long scopeKey) {
      this.scopeKey = scopeKey;
      return this;
    }

    public Builder processInstanceKey(final long processInstanceKey) {
      this.processInstanceKey = processInstanceKey;
      return this;
    }

    public Builder rootProcessInstanceKey(final @Nullable Long rootProcessInstanceKey) {
      this.rootProcessInstanceKey = rootProcessInstanceKey;
      return this;
    }

    public Builder storageOrdinal(final @Nullable Integer storageOrdinal) {
      this.storageOrdinal = storageOrdinal;
      return this;
    }

    public Builder processDefinitionKey(final long processDefinitionKey) {
      this.processDefinitionKey = processDefinitionKey;
      return this;
    }

    public Builder processDefinitionId(final String processDefinitionId) {
      this.processDefinitionId = processDefinitionId;
      return this;
    }

    public Builder tenantId(final String tenantId) {
      this.tenantId = tenantId;
      return this;
    }

    public Builder timestamp(final OffsetDateTime timestamp) {
      this.timestamp = timestamp;
      return this;
    }

    public Builder operationType(final VariableHistoryItemOperationType operationType) {
      this.operationType = operationType;
      return this;
    }

    public Builder variableOperationType(
        final VariableHistoryItemVariableOperationType variableOperationType) {
      this.variableOperationType = variableOperationType;
      return this;
    }

    public Builder elementInstanceKey(final @Nullable Long elementInstanceKey) {
      this.elementInstanceKey = elementInstanceKey;
      return this;
    }

    public Builder elementId(final @Nullable String elementId) {
      this.elementId = elementId;
      return this;
    }

    public Builder actorType(final VariableHistoryItemActorType actorType) {
      this.actorType = actorType;
      return this;
    }

    public Builder actorId(final @Nullable String actorId) {
      this.actorId = actorId;
      return this;
    }

    public Builder agentElementId(final @Nullable String agentElementId) {
      this.agentElementId = agentElementId;
      return this;
    }

    public Builder itemIndex(final @Nullable Integer itemIndex) {
      this.itemIndex = itemIndex;
      return this;
    }

    @Override
    public VariableHistoryDbModel build() {
      return new VariableHistoryDbModel(
          requireNonNull(variableHistoryItemKey, "variableHistoryItemKey"),
          requireNonNull(variableKey, "variableKey"),
          requireNonNull(name, "name"),
          requireNonNull(value, "value"),
          fullValue,
          isPreview,
          requireNonNull(scopeKey, "scopeKey"),
          requireNonNull(processInstanceKey, "processInstanceKey"),
          rootProcessInstanceKey,
          storageOrdinal,
          requireNonNull(processDefinitionKey, "processDefinitionKey"),
          requireNonNull(processDefinitionId, "processDefinitionId"),
          requireNonNull(tenantId, "tenantId"),
          requireNonNull(timestamp, "timestamp"),
          requireNonNull(operationType, "operationType"),
          requireNonNull(variableOperationType, "variableOperationType"),
          elementInstanceKey,
          elementId,
          requireNonNull(actorType, "actorType"),
          actorId,
          agentElementId,
          itemIndex);
    }
  }
}
