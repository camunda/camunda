/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util;

import static java.util.function.Predicate.not;
import static java.util.stream.Collectors.toList;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

public final class StringUtil {

  public static final Charset DEFAULT_CHARSET = StandardCharsets.UTF_8;
  private static final byte[] EMPTY_BYTES = new byte[0];

  /** Helper functions that removes nulls and empty strings and trims all remaining strings */
  public static List<String> sanitizeList(@Nullable final List<? extends @Nullable String> input) {
    return Optional.ofNullable(input).orElse(Collections.emptyList()).stream()
        .filter(Objects::nonNull)
        .map(String::trim)
        .filter(not(String::isEmpty))
        .collect(toList());
  }

  public static byte[] getBytes(final String value) {
    return getBytes(value, DEFAULT_CHARSET);
  }

  public static byte[] getBytes(final String value, final Charset charset) {
    if (charset == DEFAULT_CHARSET && value.isEmpty()) {
      return EMPTY_BYTES;
    }
    return value.getBytes(charset);
  }

  public static String fromBytes(final byte[] bytes) {
    return fromBytes(bytes, DEFAULT_CHARSET);
  }

  public static String fromBytes(final byte[] bytes, final Charset charset) {
    if (charset == DEFAULT_CHARSET && bytes.length == 0) {
      return "";
    }
    return new String(bytes, charset);
  }

  public static String limitString(final String message, final int maxLength) {
    if (message.length() > maxLength) {
      return message.substring(0, maxLength).concat("...");
    } else {
      return message;
    }
  }
}
