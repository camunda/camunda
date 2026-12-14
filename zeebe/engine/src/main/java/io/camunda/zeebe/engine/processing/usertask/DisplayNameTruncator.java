/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.usertask;

import java.text.BreakIterator;
import java.util.Locale;

/**
 * Cuts a user task display name to at most {@link #MAX_LENGTH} UTF-16 units, the unit of the
 * secondary storage column. The cut never splits a grapheme cluster (for example an emoji
 * sequence); a shortened name ends with an ellipsis. Relies on the extended grapheme cluster
 * support of {@link BreakIterator} (JDK 20+).
 */
public final class DisplayNameTruncator {

  private static final int MAX_LENGTH = 256;
  private static final String ELLIPSIS = "...";
  private static final int MAX_LENGTH_BEFORE_ELLIPSIS = MAX_LENGTH - ELLIPSIS.length();

  private DisplayNameTruncator() {}

  public static String truncate(final String displayName) {
    if (displayName == null || displayName.length() <= MAX_LENGTH) {
      return displayName;
    }

    // Boundaries up to the limit only depend on the text before them and one following code point,
    // so a bounded window gives the same result and keeps the cost independent of the input size.
    final var window = displayName.substring(0, MAX_LENGTH);
    final var boundaries = BreakIterator.getCharacterInstance(Locale.ROOT);
    boundaries.setText(window);
    final int cut =
        boundaries.isBoundary(MAX_LENGTH_BEFORE_ELLIPSIS)
            ? MAX_LENGTH_BEFORE_ELLIPSIS
            : boundaries.preceding(MAX_LENGTH_BEFORE_ELLIPSIS);
    return window.substring(0, cut) + ELLIPSIS;
  }
}
