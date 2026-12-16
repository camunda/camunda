/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.common.variablehistory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;

import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class JsonListItemTest {

  /** The other items of the list, with the characters that end an item in plain text. */
  private static final List<String> OTHER_ITEMS = List.of("\"x,]}\"", "{\"k\":[1,\"]\"]}");

  /**
   * An agent output of 10,000 characters, longer than one read buffer of the parser, so a long list
   * holds it across several buffers.
   */
  private static final String LONG_STRING =
      "\"" + "the agent said \\\"done\\\", ".repeat(400) + "\"";

  /** An object of about 10,000 characters, with many fields and nested lists. */
  private static final String LONG_OBJECT =
      IntStream.range(0, 360)
          .mapToObj(i -> "\"step%03d\":[\"]\",{\"ok\":true}]".formatted(i))
          .collect(Collectors.joining(",", "{", "}"));

  /**
   * One item of every JSON type, with the strings and nestings that are easy to cut wrong, and the
   * text the engine writes for it.
   */
  private static Stream<Arguments> items() {
    return Stream.of(
        arguments("42", "42"),
        arguments("-2.5E10", "-2.5E10"),
        arguments("12345678901234567890", "12345678901234567890"),
        arguments("\"text\"", "\"text\""),
        arguments("\"\"", "\"\""),
        arguments("\"a\\\"b\"", "\"a\\\"b\""),
        arguments("\"c\\\\\"", "\"c\\\\\""),
        arguments("\"d,]}\"", "\"d,]}\""),
        arguments("\"éü中\"", "\"éü中\""),
        arguments("\"😀\"", "\"\\uD83D\\uDE00\""),
        arguments("null", "null"),
        arguments("true", "true"),
        arguments("false", "false"),
        arguments("[]", "[]"),
        arguments("{}", "{}"),
        arguments("[1,[2,\"]\"]]", "[1,[2,\"]\"]]"),
        arguments("{\"k\":\"}\"}", "{\"k\":\"}\"}"),
        arguments(named("a string of 10,000 characters", LONG_STRING), LONG_STRING),
        arguments(named("an object of about 10,000 characters", LONG_OBJECT), LONG_OBJECT));
  }

  private static Stream<Arguments> itemsAtEveryIndex() {
    return items()
        .map(Arguments::get)
        .flatMap(
            item ->
                IntStream.rangeClosed(0, OTHER_ITEMS.size())
                    .mapToObj(index -> arguments(item[0], item[1], index)));
  }

  /** Returns the JSON text of the value as the exporter gets it from the engine. */
  private static String engineJson(final String json) {
    return MsgPackConverter.convertToJson(MsgPackConverter.convertToMsgPack(json));
  }

  @ParameterizedTest(name = "{0} at index {2}")
  @MethodSource("itemsAtEveryIndex")
  void shouldReturnTheItemAtTheIndex(final String item, final String expected, final int index) {
    // given a list with the item at the index
    final var listItems = new ArrayList<>(OTHER_ITEMS);
    listItems.add(index, item);
    final var list = engineJson("[" + String.join(",", listItems) + "]");

    // when
    final var cut = JsonListItem.itemAt(list, index);

    // then
    assertThat(cut).isEqualTo(expected);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("items")
  void shouldReturnTheItemAtTheEndOfAListLongerThanTheReadBuffer(
      final String item, final String expected) {
    // given a list of more than 100,000 characters with the item last, so the parser reads the
    // list in several chunks before it reaches the item
    final var listItems = new ArrayList<String>();
    for (int i = 0; i < 5_000; i++) {
      listItems.addAll(OTHER_ITEMS);
    }
    listItems.add(item);
    final var list = engineJson("[" + String.join(",", listItems) + "]");

    // when
    final var cut = JsonListItem.itemAt(list, listItems.size() - 1);

    // then
    assertThat(list).hasSizeGreaterThan(100_000);
    assertThat(cut).isEqualTo(expected);
  }

  @ParameterizedTest
  @ValueSource(strings = {"{\"a\":[1]}", "\"[1]\"", "42", "null"})
  void shouldRejectAValueThatIsNotAList(final String json) {
    // when / then
    assertThatThrownBy(() -> JsonListItem.itemAt(json, 0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("Expected the value to be a list, but it starts with ");
  }

  @ParameterizedTest
  @ValueSource(ints = {2, 3, Integer.MAX_VALUE})
  void shouldRejectAnIndexPastTheEnd(final int index) {
    // when / then
    assertThatThrownBy(() -> JsonListItem.itemAt("[1,2]", index))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Expected an item at index %d, but the list has 2 items", index);
  }

  @Test
  void shouldRejectAnEmptyList() {
    // when / then
    assertThatThrownBy(() -> JsonListItem.itemAt("[]", 0))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Expected an item at index 0, but the list has 0 items");
  }

  @Test
  void shouldRejectANegativeIndex() {
    // when / then
    assertThatThrownBy(() -> JsonListItem.itemAt("[1,2]", -1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Expected a non-negative item index, but got -1");
  }

  @ParameterizedTest
  @ValueSource(strings = {"[1", "[1,{\"a\":", "[1,\"open", "[1,]", "[1 2]"})
  void shouldRejectAListThatIsBrokenBeforeTheItemEnds(final String json) {
    // when / then
    assertThatThrownBy(() -> JsonListItem.itemAt(json, 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("Expected the value to be valid JSON up to item 1, but it is not")
        .hasCauseInstanceOf(IOException.class);
  }
}
