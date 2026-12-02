/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.rest.util;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.search.filter.Operation;
import io.camunda.search.filter.Operator;
import io.camunda.zeebe.gateway.protocol.rest.AdvancedDateTimeFilter;
import io.camunda.zeebe.gateway.protocol.rest.AdvancedIntegerFilter;
import io.camunda.zeebe.gateway.protocol.rest.AdvancedStringFilter;
import io.camunda.zeebe.gateway.protocol.rest.BasicStringFilter;
import io.camunda.zeebe.gateway.protocol.rest.DecisionDefinitionTypeEnum;
import io.camunda.zeebe.gateway.rest.RestControllerTest;
import io.camunda.zeebe.gateway.rest.util.AdvancedSearchFilterUtil.InvalidFilterValue;
import java.io.UncheckedIOException;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import org.apache.commons.lang3.StringUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class AdvancedSearchFilterUtilTest {

  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  private <F, T> F constructFilter(
      final Class<F> fClass, final Class<T> pClass, final List<Operation<T>> operations)
      throws Exception {
    final var filter = fClass.getDeclaredConstructor().newInstance();
    for (final Operation<T> op : operations) {
      final var operator = op.operator();
      final var methodName = "set$%s".formatted(StringUtils.capitalize(operator.getValue()));
      final var existsName = "set$%s".formatted(StringUtils.capitalize(Operator.EXISTS.getValue()));
      final var method =
          switch (operator) {
            case IN -> filter.getClass().getMethod(methodName, List.class);
            case EXISTS, NOT_EXISTS -> filter.getClass().getMethod(existsName, Boolean.class);
            default -> filter.getClass().getMethod(methodName, pClass);
          };
      method.setAccessible(true);
      switch (operator) {
        case IN ->
            method.invoke(
                filter,
                op.values().stream()
                    .map(v -> AdvancedSearchFilterUtil.convertValue(pClass, v))
                    .toList());
        case EXISTS, NOT_EXISTS -> method.invoke(filter, operator.equals(Operator.EXISTS));
        default -> method.invoke(filter, AdvancedSearchFilterUtil.convertValue(pClass, op.value()));
      }
    }
    return filter;
  }

  private static Stream<Arguments> provideAdvancedFilterParameters() {
    final var streamBuilder = Stream.<Arguments>builder();
    // AdvancedIntegerFilter
    RestControllerTest.BASIC_LONG_OPERATIONS.stream()
        .map(ops -> ops.stream().map(RestControllerTest::toIntOperation).toList())
        .map(ops -> Arguments.of(AdvancedIntegerFilter.class, Integer.class, Integer.class, ops))
        .forEach(streamBuilder::add);
    RestControllerTest.LONG_OPERATIONS.stream()
        .map(ops -> ops.stream().map(RestControllerTest::toIntOperation).toList())
        .map(ops -> Arguments.of(AdvancedIntegerFilter.class, Integer.class, Integer.class, ops))
        .forEach(streamBuilder::add);
    // BasicStringFilter
    RestControllerTest.BASIC_STRING_OPERATIONS.stream()
        .map(ops -> Arguments.of(BasicStringFilter.class, String.class, String.class, ops))
        .forEach(streamBuilder::add);
    // BasicStringFilter - String keys to long
    RestControllerTest.BASIC_LONG_OPERATIONS.stream()
        .map(ops -> Arguments.of(BasicStringFilter.class, String.class, Long.class, ops))
        .forEach(streamBuilder::add);
    // AdvancedStringFilter
    RestControllerTest.BASIC_STRING_OPERATIONS.stream()
        .map(ops -> Arguments.of(AdvancedStringFilter.class, String.class, String.class, ops))
        .forEach(streamBuilder::add);
    RestControllerTest.STRING_OPERATIONS.stream()
        .map(ops -> Arguments.of(AdvancedStringFilter.class, String.class, String.class, ops))
        .forEach(streamBuilder::add);
    // AdvancedDateTimeFilter
    RestControllerTest.DATE_TIME_OPERATIONS.stream()
        .map(
            ops ->
                Arguments.of(AdvancedDateTimeFilter.class, String.class, OffsetDateTime.class, ops))
        .forEach(streamBuilder::add);
    return streamBuilder.build();
  }

  @ParameterizedTest
  @MethodSource("provideAdvancedFilterParameters")
  public <T> void shouldMapAdvancedFilterCorrectly(
      final Class<?> filterClass,
      final Class<T> filterValueClass,
      final Class<T> mappedClass,
      final List<Operation<T>> operations)
      throws Exception {
    // given
    final var filter = constructFilter(filterClass, filterValueClass, operations);
    // when
    final var actual = AdvancedSearchFilterUtil.mapToOperations(filter, mappedClass);
    // then
    assertThat(actual).hasSize(operations.size());
    assertThat(actual).containsExactlyInAnyOrderElementsOf(operations);
  }

  @Test
  public void shouldMapToStringOperations() {
    // given
    final var filter = new AdvancedIntegerFilter();
    filter.set$Eq(10);
    // when
    final var actual = AdvancedSearchFilterUtil.mapToOperations(filter, String.class);
    // then
    assertThat(actual).hasSize(1);
    assertThat(actual.getFirst()).isEqualTo(Operation.eq("10"));
  }

  @Test
  public void shouldMapToLongOperations() {
    // given
    final var filter = new BasicStringFilter();
    filter.set$Eq("10");
    // when
    final var actual = AdvancedSearchFilterUtil.mapToOperations(filter, Long.class);
    // then
    assertThat(actual).hasSize(1);
    assertThat(actual.getFirst()).isEqualTo(Operation.eq(10L));
  }

  @Test
  void shouldThrowExceptionWhenCannotConvert() {
    // given
    final var filter = new AdvancedIntegerFilter();
    filter.set$Eq(10);

    // when/then
    assertThatThrownBy(() -> AdvancedSearchFilterUtil.mapToOperations(filter, Boolean.class))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Could not convert request value [10] to [java.lang.Boolean]");
  }

  @Test
  void shouldThrowExceptionWhenDateInvalid() {
    // given
    final var filter = new AdvancedDateTimeFilter();
    filter.set$Eq("2023-11-11T10:10:10.1010+0100");

    // when/then
    assertThatThrownBy(() -> AdvancedSearchFilterUtil.mapToOperations(filter, OffsetDateTime.class))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Failed to parse date-time: [2023-11-11T10:10:10.1010+0100]");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"{}", "{\"$in\": []}", "{\"$notIn\": []}", "{\"$in\": [], \"$notIn\": []}"})
  void shouldReportEmptyWhenNoOperatorYieldsAValue(final String json) {
    // when / then
    assertThat(AdvancedSearchFilterUtil.findInvalidFilterValue(basicStringFilter(json)))
        .contains(InvalidFilterValue.EMPTY);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        // the null drops the whole list, a sibling operator alone then decides what matches
        "{\"$in\": [null]}",
        "{\"$notIn\": [null]}",
        "{\"$in\": [null], \"$notIn\": [null]}",
        "{\"$in\": [null], \"$notIn\": []}",
        "{\"$in\": [null, \"123\"], \"$notIn\": []}",
        "{\"$in\": [], \"$notIn\": [null]}",
        "{\"$in\": [], \"$notIn\": [null, \"123\"]}",
        "{\"$in\": [null, \"1\"], \"$eq\": \"2\"}",
        "{\"$in\": [null, \"1\"], \"$neq\": \"2\"}",
        "{\"$in\": [null, \"1\"], \"$exists\": true}",
        "{\"$notIn\": [\"1\", null], \"$eq\": \"2\"}",
        "{\"$notIn\": [\"1\", null], \"$exists\": true}"
      })
  void shouldReportNullListValue(final String json) {
    // when / then
    assertThat(AdvancedSearchFilterUtil.findInvalidFilterValue(basicStringFilter(json)))
        .contains(InvalidFilterValue.NULL_LIST_VALUE);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{\"$eq\": \"123\"}",
        "{\"$in\": [\"1\", \"2\"]}",
        "{\"$notIn\": [\"1\", \"2\"]}",
        "{\"$in\": [\"123\"], \"$notIn\": [\"456\"]}",
        "{\"$exists\": false}",
        // an explicit empty list cannot be told from an absent one, the model defaults both to
        // [], so it stays accepted next to another operator
        "{\"$in\": [\"123\"], \"$notIn\": []}",
        "{\"$in\": [], \"$notIn\": [\"123\"]}",
        "{\"$neq\": \"1\", \"$in\": []}",
        "{\"$eq\": \"123\", \"$in\": []}",
        "{\"$eq\": \"123\", \"$notIn\": []}"
      })
  void shouldReportNoIssueForUsableFilter(final String json) {
    // when / then
    assertThat(AdvancedSearchFilterUtil.findInvalidFilterValue(basicStringFilter(json))).isEmpty();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("providePlainValues")
  void shouldReportNoIssueForPlainValue(final String name, final Object value) {
    // when / then
    assertThat(AdvancedSearchFilterUtil.findInvalidFilterValue(value)).isEmpty();
  }

  private static Stream<Arguments> providePlainValues() {
    return Stream.of(
        Arguments.of("string", "ACTIVE"),
        Arguments.of("boolean", true),
        Arguments.of("list", Collections.singletonList(null)),
        Arguments.of("enum", DecisionDefinitionTypeEnum.DECISION_TABLE));
  }

  private static BasicStringFilter basicStringFilter(final String json) {
    try {
      return OBJECT_MAPPER.readValue(json, BasicStringFilter.class);
    } catch (final JsonProcessingException e) {
      throw new UncheckedIOException(e);
    }
  }
}
