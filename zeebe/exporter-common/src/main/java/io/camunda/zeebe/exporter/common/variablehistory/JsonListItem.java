/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.common.variablehistory;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import java.io.IOException;
import org.jspecify.annotations.NullMarked;

/** Cuts one item out of the JSON text of a list, without reading the items after it. */
@NullMarked
final class JsonListItem {

  // the engine reads variables without these limits, so a value it accepted must not hit one here
  private static final JsonFactory FACTORY =
      JsonFactory.builder()
          .streamReadConstraints(
              StreamReadConstraints.builder()
                  .maxStringLength(Integer.MAX_VALUE)
                  .maxNumberLength(Integer.MAX_VALUE)
                  .maxNestingDepth(Integer.MAX_VALUE)
                  .maxNameLength(Integer.MAX_VALUE)
                  .build())
          // the names are user-defined and unbounded, so a shared symbol table would only churn
          // on them
          .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
          .build();

  private JsonListItem() {}

  /**
   * Returns the JSON text of the item at the zero-based index, exactly as it is written in the
   * list. For example, {@code itemAt("[1,\"b\"]", 1)} returns {@code "b"} with its quotes.
   *
   * @throws IllegalArgumentException if the JSON is not a list, has no item at the index, or is
   *     broken before the item ends
   */
  static String itemAt(final String json, final int index) {
    if (index < 0) {
      throw new IllegalArgumentException(
          "Expected a non-negative item index, but got %d".formatted(index));
    }

    try (final JsonParser parser = FACTORY.createParser(json)) {
      final var firstToken = parser.nextToken();
      if (firstToken != JsonToken.START_ARRAY) {
        throw new IllegalArgumentException(
            "Expected the value to be a list, but it starts with %s".formatted(firstToken));
      }
      for (int i = 0; i < index; i++) {
        if (parser.nextToken() == JsonToken.END_ARRAY) {
          throw noItemAt(index, i);
        }
        parser.skipChildren();
      }
      if (parser.nextToken() == JsonToken.END_ARRAY) {
        throw noItemAt(index, index);
      }

      final var start = (int) parser.currentTokenLocation().getCharOffset();
      parser.skipChildren();
      // the parser reads a string lazily, so the end of a string item is known only once read
      parser.finishToken();
      final var end = (int) parser.currentLocation().getCharOffset();
      if (start < 0 || end <= start || end > json.length()) {
        throw new IllegalArgumentException(
            "Expected the item to lie within the value of %d characters, but it spans [%d, %d)"
                .formatted(json.length(), start, end));
      }
      return json.substring(start, end);
    } catch (final IOException e) {
      // the parser's message can quote the value, which may hold sensitive data
      throw new IllegalArgumentException(
          "Expected the value to be valid JSON up to item %d, but it is not".formatted(index), e);
    }
  }

  private static IllegalArgumentException noItemAt(final int index, final int size) {
    return new IllegalArgumentException(
        "Expected an item at index %d, but the list has %d items".formatted(index, size));
  }
}
