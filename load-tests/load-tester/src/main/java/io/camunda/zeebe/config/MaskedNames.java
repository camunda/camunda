/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.jspecify.annotations.NullMarked;

/**
 * Gives the entries of a map of sections, such as the worker overrides, a key that can be printed.
 *
 * <p>A name that is not made of letters, digits, dots, dashes and underscores is not printed, as it
 * could break the line: the entry is keyed {@code ****}, {@code ****2}, {@code ****3} and so on
 * instead, in the order in which the names are first seen. Two names never get the same key, and a
 * name gets the same key every time it is asked for, so that clients that share the instance agree
 * on it and an inherited entry is not taken for an overridden one.
 */
@NullMarked
final class MaskedNames {

  private static final Pattern PRINTABLE = Pattern.compile("[A-Za-z0-9._-]+");

  private final Map<String, String> keysByName = new HashMap<>();

  String keyOf(final String name) {
    if (PRINTABLE.matcher(name).matches()) {
      return name;
    }
    final var known = keysByName.get(name);
    if (known != null) {
      return known;
    }
    final var key =
        keysByName.isEmpty()
            ? ValueRenderer.MASKED
            : ValueRenderer.MASKED + (keysByName.size() + 1);
    keysByName.put(name, key);
    return key;
  }
}
