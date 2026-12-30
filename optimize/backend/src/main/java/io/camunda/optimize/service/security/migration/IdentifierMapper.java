/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.security.migration;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Turns Management Identity values into ids the store accepts: characters outside the CSL id
 * pattern become {@code _}, ids are cut at 256 characters, and two values that end up equal get a
 * deterministic suffix, so the same input always gives the same id. Ids are kept per kind, because
 * a user and a client may share a value without clashing in the store.
 */
final class IdentifierMapper {

  /** What an id names; each kind has its own id space. */
  enum IdKind {
    ROLE,
    USER,
    GROUP,
    CLIENT,
    MAPPING_RULE
  }

  static final int MAX_LENGTH = 256;
  private static final int SUFFIX_LENGTH = 9;

  private final Map<IdKind, Map<String, String>> originalById = new EnumMap<>(IdKind.class);
  private final Map<String, String> idByKindAndOriginal = new HashMap<>();

  /** Keeps an id out of reach, so no migrated value takes it. */
  void reserve(final IdKind kind, final String id) {
    originalById.computeIfAbsent(kind, ignored -> new HashMap<>()).put(id, null);
  }

  /** The store id for the value, or empty when no valid id can be derived from it. */
  Optional<String> map(final IdKind kind, final Pattern pattern, final String original) {
    final String key = kind + "\u0000" + original;
    final String known = idByKindAndOriginal.get(key);
    if (known != null) {
      return Optional.of(known);
    }
    final String sanitized = sanitize(original, pattern);
    if (sanitized == null) {
      return Optional.empty();
    }
    final Map<String, String> taken =
        originalById.computeIfAbsent(kind, ignored -> new HashMap<>());
    String id = sanitized;
    if (taken.containsKey(id) && !original.equals(taken.get(id))) {
      final String suffix = "_" + hash(original);
      id =
          sanitized.substring(0, Math.min(sanitized.length(), MAX_LENGTH - SUFFIX_LENGTH)) + suffix;
    }
    taken.put(id, original);
    idByKindAndOriginal.put(key, id);
    return Optional.of(id);
  }

  private static String sanitize(final String original, final Pattern pattern) {
    if (original.length() <= MAX_LENGTH && pattern.matcher(original).matches()) {
      return original;
    }
    final StringBuilder result = new StringBuilder();
    original
        .codePoints()
        .forEach(
            codePoint -> {
              final String character = new String(Character.toChars(codePoint));
              result.append(pattern.matcher(character).matches() ? character : "_");
            });
    final String cut =
        result.length() > MAX_LENGTH ? result.substring(0, MAX_LENGTH) : result.toString();
    return pattern.matcher(cut).matches() ? cut : null;
  }

  private static String hash(final String value) {
    try {
      final byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest, 0, 4);
    } catch (final NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
