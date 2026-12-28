/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.util;

import java.text.BreakIterator;
import java.util.Locale;
import org.jspecify.annotations.NullMarked;

/**
 * Cuts a text to at most a given number of UTF-16 units, the unit of the secondary storage columns.
 * The cut never splits a grapheme cluster (for example an emoji sequence); a shortened text ends
 * with an ellipsis. Relies on the extended grapheme cluster support of {@link BreakIterator} (JDK
 * 20+).
 */
@NullMarked
public final class TextTruncator {

  private static final String ELLIPSIS = "...";

  private TextTruncator() {}

  /**
   * @param text the text to cut
   * @param maxLength the maximum length of the result in UTF-16 units, ellipsis included; must be
   *     greater than the length of the ellipsis
   * @return the text if it fits, otherwise its longest prefix of whole grapheme clusters that fits
   *     with the ellipsis, followed by the ellipsis
   */
  public static String truncate(final String text, final int maxLength) {
    if (text.length() <= maxLength) {
      return text;
    }

    // Boundaries up to the limit only depend on the text before them and one following code point,
    // so a bounded window gives the same result and keeps the cost independent of the input size.
    final var maxLengthBeforeEllipsis = maxLength - ELLIPSIS.length();
    final var window = text.substring(0, maxLength);
    final var boundaries = BreakIterator.getCharacterInstance(Locale.ROOT);
    boundaries.setText(window);
    final int cut =
        boundaries.isBoundary(maxLengthBeforeEllipsis)
            ? maxLengthBeforeEllipsis
            : boundaries.preceding(maxLengthBeforeEllipsis);
    return window.substring(0, cut) + ELLIPSIS;
  }
}
