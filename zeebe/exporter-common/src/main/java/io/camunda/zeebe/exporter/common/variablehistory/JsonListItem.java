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
import org.jspecify.annotations.Nullable;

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
   * list. Returns null when the JSON is not a list, has no item at the index, or is broken before
   * the item ends. For example, {@code itemAt("[1,\"b\"]", 1)} returns {@code "b"} with its quotes.
   */
  static @Nullable String itemAt(final String json, final int index) {
    if (index < 0) {
      return null;
    }

    try (final JsonParser parser = FACTORY.createParser(json)) {
      if (parser.nextToken() != JsonToken.START_ARRAY) {
        return null;
      }
      for (int i = 0; i < index; i++) {
        if (!isItem(parser.nextToken())) {
          return null;
        }
        parser.skipChildren();
      }
      if (!isItem(parser.nextToken())) {
        return null;
      }

      final int start = (int) parser.currentTokenLocation().getCharOffset();
      parser.skipChildren();
      // the parser reads a string lazily, so the end of a string item is known only once read
      parser.finishToken();
      final int end = (int) parser.currentLocation().getCharOffset();
      // a wrong offset must fall back to the whole value, not fail the export of the partition
      if (start < 0 || end <= start || end > json.length()) {
        return null;
      }
      return json.substring(start, end);
    } catch (final IOException e) {
      return null;
    }
  }

  private static boolean isItem(final @Nullable JsonToken token) {
    return token != null && token != JsonToken.END_ARRAY;
  }
}
