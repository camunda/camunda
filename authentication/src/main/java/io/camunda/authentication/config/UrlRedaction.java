/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

/**
 * Makes a configured URL safe to log: keeps scheme, host and path, replaces user-info, the query
 * and the fragment's contents with an ellipsis, and escapes control characters. Works on the
 * string, so an invalid URI is redacted too.
 */
final class UrlRedaction {

  private static final String ELLIPSIS = "…";

  /** {@code LINE SEPARATOR} (U+2028) and {@code PARAGRAPH SEPARATOR} (U+2029). */
  private static final int LINE_SEPARATOR = 0x2028;

  private static final int PARAGRAPH_SEPARATOR = 0x2029;

  private UrlRedaction() {}

  /**
   * @param url the configured value, possibly blank, a template, or malformed
   * @return the redacted value, or the input unchanged when there is nothing to strip
   */
  static String redact(final String url) {
    if (url == null || url.isEmpty()) {
      return url;
    }
    return escapeControlCharacters(withoutFragment(withoutQuery(withoutUserInfo(url))));
  }

  private static String withoutUserInfo(final String url) {
    final var authorityStart = authorityStart(url);
    final var authorityEnd = endOfAuthority(url, authorityStart);
    // lastIndexOf so a '@' in the credentials themselves does not end the user-info early.
    final var at = url.lastIndexOf('@', authorityEnd - 1);
    return at < authorityStart
        ? url
        : url.substring(0, authorityStart) + ELLIPSIS + "@" + url.substring(at + 1);
  }

  private static String withoutQuery(final String url) {
    final var queryStart = url.indexOf('?');
    if (queryStart < 0) {
      return url;
    }
    final var fragmentStart = url.indexOf('#', queryStart);
    return fragmentStart < 0
        ? url.substring(0, queryStart) + ELLIPSIS
        : url.substring(0, queryStart) + ELLIPSIS + url.substring(fragmentStart);
  }

  /** Keeps the {@code '#'} so the log still points at it, drops what it carries. */
  private static String withoutFragment(final String url) {
    final var fragmentStart = url.indexOf('#');
    if (fragmentStart < 0 || fragmentStart == url.length() - 1) {
      return url;
    }
    return url.substring(0, fragmentStart + 1) + ELLIPSIS;
  }

  /**
   * Where the authority begins: after {@code scheme://}, after a scheme-relative {@code //}, or at
   * the start of a value that lost its scheme ({@code user:pw@idp.example.com/jwks}), which can
   * carry credentials all the same.
   */
  private static int authorityStart(final String url) {
    final var schemeEnd = url.indexOf("://");
    if (schemeEnd >= 0 && isBeforeQueryAndFragment(url, schemeEnd)) {
      return schemeEnd + 3;
    }
    return url.startsWith("//") ? 2 : 0;
  }

  /** Whether {@code index} lies before any query or fragment, which are dropped anyway. */
  private static boolean isBeforeQueryAndFragment(final String url, final int index) {
    final var query = url.indexOf('?');
    final var fragment = url.indexOf('#');
    return (query < 0 || query > index) && (fragment < 0 || fragment > index);
  }

  private static int endOfAuthority(final String url, final int from) {
    var end = url.length();
    for (final char delimiter : new char[] {'/', '?', '#'}) {
      final var at = url.indexOf(delimiter, from);
      if (at >= 0 && at < end) {
        end = at;
      }
    }
    return end;
  }

  private static String escapeControlCharacters(final String value) {
    if (value.chars().noneMatch(UrlRedaction::mustBeEscaped)) {
      return value;
    }
    final var escaped = new StringBuilder(value.length());
    value
        .chars()
        .forEach(c -> escaped.append(mustBeEscaped(c) ? String.format("\\u%04x", c) : (char) c));
    return escaped.toString();
  }

  private static boolean mustBeEscaped(final int c) {
    return Character.isISOControl(c) || c == LINE_SEPARATOR || c == PARAGRAPH_SEPARATOR;
  }
}
