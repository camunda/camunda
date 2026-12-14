/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemActorType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemOperationType;
import io.camunda.search.entities.VariableHistoryItemEntity.VariableHistoryItemVariableOperationType;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;

class VariableHistoryDbModelTest {

  private static final int SIZE_LIMIT = 10;

  /** A character outside the basic plane, stored as a surrogate pair of two chars. */
  private static final String EMOJI = "😀";

  @Test
  void shouldKeepShortValueWithoutPreview() {
    // given
    final var model = history("short");

    // when
    final var result = model.truncateValue(SIZE_LIMIT, null);

    // then
    assertThat(result.value()).isEqualTo("short");
    assertThat(result.fullValue()).isNull();
    assertThat(result.isPreview()).isFalse();
  }

  @Test
  void shouldCutLongValueAndKeepFullValue() {
    // given
    final var longValue = "0123456789-and-more";
    final var model = history(longValue);

    // when
    final var result = model.truncateValue(SIZE_LIMIT, null);

    // then
    assertThat(result.value()).isEqualTo("0123456789");
    assertThat(result.fullValue()).isEqualTo(longValue);
    assertThat(result.isPreview()).isTrue();
  }

  @Test
  void shouldCutToByteLimit() {
    // given: ten two-byte characters, as a vendor with a byte limit (Oracle) would see them
    final var longValue = "ä".repeat(10);
    final var model = history(longValue);

    // when: the character limit alone would keep all of them, the byte limit keeps three
    final var result = model.truncateValue(100, 7);

    // then
    assertThat(result.value()).isEqualTo("äää");
    assertThat(result.fullValue()).isEqualTo(longValue);
    assertThat(result.isPreview()).isTrue();
  }

  @Test
  void shouldNotSplitSurrogatePairWhenCutting() {
    // given: the character limit falls between the two halves of the emoji
    final var longValue = "a".repeat(SIZE_LIMIT - 1) + EMOJI + "tail";

    // when
    final var result = history(longValue).truncateValue(SIZE_LIMIT, null);

    // then
    assertThat(result.value()).isEqualTo("a".repeat(SIZE_LIMIT - 1));
    assertThat(result.fullValue()).isEqualTo(longValue);
    assertThat(result.isPreview()).isTrue();
  }

  @Test
  void shouldKeepSurrogatePairThatFitsTheLimit() {
    // given: the emoji ends exactly at the character limit
    final var longValue = "a".repeat(SIZE_LIMIT - 2) + EMOJI + "tail";

    // when
    final var result = history(longValue).truncateValue(SIZE_LIMIT, null);

    // then
    assertThat(result.value()).isEqualTo("a".repeat(SIZE_LIMIT - 2) + EMOJI);
    assertThat(result.fullValue()).isEqualTo(longValue);
  }

  @Test
  void shouldKeepFullValueWhenCutTwice() {
    // given
    final var longValue = "0123456789-and-more";
    final var cutOnce = history(longValue).truncateValue(SIZE_LIMIT, null);

    // when
    final var cutTwice = cutOnce.truncateValue(SIZE_LIMIT, null);

    // then
    assertThat(cutTwice).isEqualTo(cutOnce);
    assertThat(cutTwice.fullValue()).isEqualTo(longValue);
  }

  @Test
  void shouldRestoreWholeValueWhenLimitIsLargeEnough() {
    // given
    final var longValue = "0123456789-and-more";
    final var cutValue = history(longValue).truncateValue(SIZE_LIMIT, null);

    // when
    final var result = cutValue.truncateValue(100, null);

    // then
    assertThat(result.value()).isEqualTo(longValue);
    assertThat(result.fullValue()).isNull();
    assertThat(result.isPreview()).isFalse();
  }

  @Test
  void shouldRejectBuildWithoutRequiredField() {
    // given
    final var builder = new VariableHistoryDbModel.Builder().variableHistoryItemKey(1L);

    // when / then
    assertThatThrownBy(builder::build)
        .isInstanceOf(NullPointerException.class)
        .hasMessage("variableKey");
  }

  @Test
  void shouldKeepAllOtherFieldsWhenCutting() {
    // given
    final var model =
        new VariableHistoryDbModel.Builder()
            .variableHistoryItemKey(1L)
            .variableKey(2L)
            .name("name")
            .value("0123456789-and-more")
            .scopeKey(3L)
            .processInstanceKey(4L)
            .rootProcessInstanceKey(5L)
            .storageOrdinal(6)
            .processDefinitionKey(7L)
            .processDefinitionId("process")
            .tenantId("tenant")
            .timestamp(OffsetDateTime.parse("2026-12-11T10:00:00Z"))
            .operationType(VariableHistoryItemOperationType.UPDATE)
            .variableOperationType(VariableHistoryItemVariableOperationType.JOB_COMPLETION)
            .elementInstanceKey(8L)
            .elementId("element")
            .actorType(VariableHistoryItemActorType.CLIENT)
            .actorId("actor")
            .agentElementId("agent")
            .itemIndex(9)
            .build();

    // when
    final var result = model.truncateValue(SIZE_LIMIT, null);

    // then
    assertThat(result)
        .usingRecursiveComparison()
        .ignoringFields("value", "fullValue", "isPreview")
        .isEqualTo(model);
  }

  private static VariableHistoryDbModel history(final String value) {
    return new VariableHistoryDbModel.Builder()
        .variableHistoryItemKey(1L)
        .variableKey(2L)
        .name("name")
        .value(value)
        .scopeKey(3L)
        .processInstanceKey(4L)
        .processDefinitionKey(5L)
        .processDefinitionId("process")
        .tenantId("tenant")
        .timestamp(OffsetDateTime.parse("2026-12-11T10:00:00Z"))
        .operationType(VariableHistoryItemOperationType.CREATE)
        .variableOperationType(VariableHistoryItemVariableOperationType.API)
        .actorType(VariableHistoryItemActorType.USER)
        .build();
  }
}
