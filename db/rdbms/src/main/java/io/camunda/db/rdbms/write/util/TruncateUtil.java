/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.db.rdbms.write.util;

import java.nio.charset.StandardCharsets;

public class TruncateUtil {

  /**
   * Cuts the value to the character limit and then to the optional byte limit. The cut never splits
   * a surrogate pair, so a pair that does not fit is dropped as a whole.
   */
  public static String truncateValue(
      final String value, final int sizeLimit, final Integer byteLimit) {
    if (value == null) {
      return null;
    }

    var truncatedValue = value;

    if (truncatedValue.length() > sizeLimit) {
      truncatedValue = truncateChars(truncatedValue, sizeLimit);
    }

    if ((byteLimit != null && truncatedValue.getBytes(StandardCharsets.UTF_8).length > byteLimit)) {
      truncatedValue = truncateBytes(truncatedValue, byteLimit);
    }
    return truncatedValue;
  }

  private static String truncateChars(final String value, final int sizeLimit) {
    int end = sizeLimit;
    // the value is longer than the limit, so charAt(end) exists; step back when the cut would leave
    // the first half of a surrogate pair at the end
    if (end > 0
        && Character.isHighSurrogate(value.charAt(end - 1))
        && Character.isLowSurrogate(value.charAt(end))) {
      end--;
    }
    return value.substring(0, end);
  }

  /**
   * Truncates the given string to ensure that its byte representation does not exceed the specified
   * maximum byte size. This is necessary for DB vendors, which have a limit on the byte size for
   * char columns. Currently, this is needed for Oracle's varchar2 only.
   *
   * @param original the original string to truncate
   * @param maxBytes the maximum allowed byte size
   * @return the truncated string, or an empty string if it cannot be truncated to fit within the
   *     limit
   */
  public static String truncateBytes(final String original, final int maxBytes) {
    final byte[] bytes = original.getBytes(StandardCharsets.UTF_8);

    if (bytes.length <= maxBytes) {
      return original;
    }

    // cut at maxBytes, then step back over UTF-8 continuation bytes (10xxxxxx) so the cut never
    // lands inside a character
    int end = maxBytes;
    while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
      end--;
    }
    return new String(bytes, 0, end, StandardCharsets.UTF_8);
  }
}
