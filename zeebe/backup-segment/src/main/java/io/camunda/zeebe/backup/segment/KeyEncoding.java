/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Strict, locale-independent encoding and substring parsing helpers for object-store key segments.
 */
final class KeyEncoding {

  private static final HexFormat UPPER_HEX = HexFormat.of().withUpperCase();
  private static final int INDEX_WIDTH = 20;
  private static final int UUID_LENGTH = 36;

  private KeyEncoding() {}

  /**
   * RFC 3986 percent-encoding of everything outside the unreserved set ({@code A-Za-z0-9-._~});
   * lone {@code .} and {@code ..} segments are also percent-encoded to prevent path traversal.
   * Rejects unpaired UTF-16 surrogates instead of replacing them with {@code '?'}.
   */
  static String encode(final String value) {
    if (value.isEmpty()) {
      throw new IllegalArgumentException("Key segment must not be empty");
    }
    return switch (value) {
      case "." -> "%2E";
      case ".." -> "%2E%2E";
      default -> encodeNonDot(value);
    };
  }

  private static String encodeNonDot(final String value) {
    if (isAllUnreservedAscii(value)) {
      return value;
    }
    final var encoded = encodeUtf8Strict(value);
    final var out = new StringBuilder(encoded.remaining() + 8);
    while (encoded.hasRemaining()) {
      final byte b = encoded.get();
      final int u = b & 0xFF;
      if (isUnreservedAscii(u)) {
        out.append((char) u);
      } else {
        out.append('%').append(UPPER_HEX.toHexDigits(b));
      }
    }
    return out.toString();
  }

  /**
   * Decodes a canonical key segment produced by {@link #encode(String)}.
   *
   * <p>Plain unreserved ASCII segments return {@code value} directly with zero allocations.
   * Percent-encoded segments must use uppercase hex ({@code %00}–{@code %FF}), escape only bytes
   * outside the unreserved ASCII set (except the lone {@code %2E} / {@code %2E%2E} dot segments),
   * and decode as valid UTF-8. Every accepted input satisfies {@code
   * encode(decodeCanonical(raw)).equals(raw)}.
   */
  static String decodeCanonical(final String value) {
    if (value.isEmpty() || ".".equals(value) || "..".equals(value)) {
      throw new IllegalArgumentException("Invalid key segment: " + value);
    }
    if ("%2E".equals(value)) {
      return ".";
    }
    if ("%2E%2E".equals(value)) {
      return "..";
    }

    final int firstEscape = scanUntilPercent(value);
    if (firstEscape < 0) {
      return value;
    }

    final var bytes = new byte[value.length()];
    int byteCount = 0;
    for (int i = 0; i < firstEscape; i++) {
      bytes[byteCount++] = (byte) value.charAt(i);
    }
    for (int i = firstEscape; i < value.length(); i++) {
      final char c = value.charAt(i);
      if (c == '%') {
        if (i + 2 >= value.length()) {
          throw new IllegalArgumentException("Truncated percent-encoding in key segment: " + value);
        }
        final int hi = upperHexValue(value.charAt(i + 1));
        final int lo = upperHexValue(value.charAt(i + 2));
        if (hi < 0 || lo < 0) {
          throw new IllegalArgumentException(
              "Invalid or non-canonical percent-encoding in key segment: " + value);
        }
        final int decoded = (hi << 4) | lo;
        if (isUnreservedAscii(decoded)) {
          throw new IllegalArgumentException(
              "Unnecessary percent-encoding of unreserved byte in key segment: " + value);
        }
        bytes[byteCount++] = (byte) decoded;
        i += 2;
      } else if (c <= 0x7F && isUnreservedAscii(c)) {
        bytes[byteCount++] = (byte) c;
      } else {
        throw new IllegalArgumentException(
            "Unescaped character outside key segment grammar in: " + value);
      }
    }
    return decodeUtf8Strict(bytes, 0, byteCount, "Invalid UTF-8 in key segment: " + value);
  }

  /**
   * Encodes {@code value} as strict UTF-8, throwing {@link IllegalArgumentException} on surrogates.
   */
  static ByteBuffer encodeUtf8Strict(final String value) {
    try {
      return StandardCharsets.UTF_8
          .newEncoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .encode(CharBuffer.wrap(value));
    } catch (final CharacterCodingException e) {
      throw new IllegalArgumentException("Malformed Unicode string: " + e.getMessage(), e);
    }
  }

  /** Decodes {@code bytes[offset..offset+length)} as strict UTF-8. */
  static String decodeUtf8Strict(
      final byte[] bytes, final int offset, final int length, final String errorMessage) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes, offset, length))
          .toString();
    } catch (final CharacterCodingException e) {
      throw new IllegalArgumentException(errorMessage, e);
    }
  }

  /** Formats a non-negative journal index as 20 ASCII digits, independent of JVM locale. */
  static String formatIndex20(final long index) {
    if (index < 0) {
      throw new IllegalArgumentException("Expected a non-negative index, but got " + index);
    }
    final var digits = new char[INDEX_WIDTH];
    Arrays.fill(digits, '0');
    long remaining = index;
    for (int i = INDEX_WIDTH - 1; i >= 0 && remaining > 0; i--) {
      digits[i] = (char) ('0' + (remaining % 10));
      remaining /= 10;
    }
    return new String(digits);
  }

  /**
   * Parses a canonical non-negative ASCII decimal integer (no leading zeros except {@code "0"}).
   */
  static OptionalInt parseCanonicalPartition(final String value) {
    if (value.isEmpty() || (value.length() > 1 && value.charAt(0) == '0')) {
      return OptionalInt.empty();
    }
    long parsed = 0;
    for (int i = 0; i < value.length(); i++) {
      final char c = value.charAt(i);
      if (c < '0' || c > '9') {
        return OptionalInt.empty();
      }
      parsed = parsed * 10 + (c - '0');
      if (parsed > Integer.MAX_VALUE) {
        return OptionalInt.empty();
      }
    }
    return OptionalInt.of((int) parsed);
  }

  /** Parses an exact 20-character ASCII decimal non-negative {@code long}. */
  static OptionalLong parseIndex20(final String value) {
    if (value.length() != INDEX_WIDTH) {
      return OptionalLong.empty();
    }
    long parsed = 0;
    for (int i = 0; i < INDEX_WIDTH; i++) {
      final char c = value.charAt(i);
      if (c < '0' || c > '9') {
        return OptionalLong.empty();
      }
      final int digit = c - '0';
      if (parsed > (Long.MAX_VALUE - digit) / 10) {
        return OptionalLong.empty();
      }
      parsed = parsed * 10 + digit;
    }
    return OptionalLong.of(parsed);
  }

  /** Returns {@code true} iff {@code value} is a canonical lowercase 36-char hyphenated UUID. */
  static boolean isCanonicalUuid(final String value) {
    if (value.length() != UUID_LENGTH) {
      return false;
    }
    for (int i = 0; i < UUID_LENGTH; i++) {
      final char c = value.charAt(i);
      if (i == 8 || i == 13 || i == 18 || i == 23) {
        if (c != '-') {
          return false;
        }
      } else if (!isLowerHex(c)) {
        return false;
      }
    }
    return true;
  }

  static boolean isLowerHex(final String value, final int expectedLength) {
    if (value.length() != expectedLength) {
      return false;
    }
    for (int i = 0; i < expectedLength; i++) {
      if (!isLowerHex(value.charAt(i))) {
        return false;
      }
    }
    return true;
  }

  /**
   * Scans {@code value} verifying unreserved ASCII characters until the first {@code '%'}
   * (returning its index) or {@code -1} if no escapes are present.
   */
  private static int scanUntilPercent(final String value) {
    for (int i = 0; i < value.length(); i++) {
      final char c = value.charAt(i);
      if (c == '%') {
        return i;
      }
      if (c > 0x7F || !isUnreservedAscii(c)) {
        throw new IllegalArgumentException(
            "Unescaped character outside key segment grammar in: " + value);
      }
    }
    return -1;
  }

  private static boolean isAllUnreservedAscii(final String value) {
    for (int i = 0; i < value.length(); i++) {
      final char c = value.charAt(i);
      if (c > 0x7F || !isUnreservedAscii(c)) {
        return false;
      }
    }
    return true;
  }

  private static boolean isLowerHex(final char c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
  }

  private static int upperHexValue(final char c) {
    if (c >= '0' && c <= '9') {
      return c - '0';
    }
    if (c >= 'A' && c <= 'F') {
      return c - 'A' + 10;
    }
    return -1;
  }

  private static boolean isUnreservedAscii(final int b) {
    return (b >= 'A' && b <= 'Z')
        || (b >= 'a' && b <= 'z')
        || (b >= '0' && b <= '9')
        || b == '-'
        || b == '_'
        || b == '.'
        || b == '~';
  }
}
