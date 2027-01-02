/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Turns the value of a setting into the text that is printed for it.
 *
 * <p>Text is printed as it is only when it is plain, so no value can put a line break in the log.
 * An address, which is a setting whose name ends in {@code address}, {@code url}, {@code uri} or
 * {@code endpoint}, or any text that is not plain, is printed as scheme, host and port. A
 * credential that is written into a plain value is printed like any other value.
 */
@NullMarked
final class ValueRenderer {

  static final String MASKED = "****";

  private static final List<String> ADDRESS_SUFFIXES = List.of("address", "url", "uri", "endpoint");
  private static final int MAX_PORT = 65_535;
  private static final long NANOS_PER_MILLI = Duration.ofMillis(1).toNanos();
  private static final List<DurationUnit> WHOLE_DURATION_UNITS =
      List.of(
          new DurationUnit(Duration.ofHours(1), "h"),
          new DurationUnit(Duration.ofMinutes(1), "m"),
          new DurationUnit(Duration.ofSeconds(1), "s"));

  /**
   * The text that is printed as it is: letters, digits and a few separators. It has no line break
   * and no colon or at sign, so the user information of an address does not pass for it.
   */
  private static final Pattern PLAIN = Pattern.compile("[\\p{L}\\p{N} ._/,<>-]*");

  private static final Pattern WORD_BOUNDARY = Pattern.compile("([a-z0-9])([A-Z])");

  private ValueRenderer() {}

  /** The settings by path with the value as it is printed, left out when it is not set. */
  static Map<String, String> renderAll(final Map<String, @Nullable Object> values) {
    final var rendered = new TreeMap<String, String>();
    values.forEach(
        (name, value) -> render(name, value).ifPresent(text -> rendered.put(name, text)));
    return rendered;
  }

  /**
   * The value as it is printed, or empty when the setting is not set. A list is printed as its
   * entries separated by a comma, or masked as a whole when an entry has a comma of its own, as the
   * entries could not be told apart.
   */
  static Optional<String> render(final String name, final @Nullable Object value) {
    if (value == null) {
      return Optional.empty();
    }
    if (value == Settings.UNREADABLE) {
      return Optional.of(MASKED);
    }
    if (value instanceof final Collection<?> entries) {
      return Optional.of(renderList(name, entries));
    }
    return Optional.of(renderSingle(name, value));
  }

  private static String renderList(final String name, final Collection<?> entries) {
    if (entries.stream().anyMatch(entry -> String.valueOf(entry).contains(","))) {
      return MASKED;
    }
    return entries.stream()
        .map(entry -> render(name, entry).orElse(""))
        .collect(Collectors.joining(","));
  }

  private static String renderSingle(final String name, final Object value) {
    return switch (value) {
      case final Enum<?> constant -> kebabCase(constant.name());
      case final Duration duration -> duration(duration);
      case final Double number -> decimal(number.toString(), Double.isFinite(number));
      case final Float number -> decimal(number.toString(), Float.isFinite(number));
      case final URI uri -> address(uri.toString());
      case final CharSequence text -> text(name, text.toString());
      default -> String.valueOf(value);
    };
  }

  private static String text(final String name, final String value) {
    final var lastSegment = name.substring(name.lastIndexOf('.') + 1);
    final var isAddress = ADDRESS_SUFFIXES.stream().anyMatch(lastSegment::endsWith);
    return isAddress || !PLAIN.matcher(value).matches() ? address(value) : value;
  }

  /** The number without an exponent and without trailing zeros, such as {@code 0.0001}. */
  private static String decimal(final String number, final boolean finite) {
    return finite ? new BigDecimal(number).stripTrailingZeros().toPlainString() : number;
  }

  /**
   * The duration in the largest unit that holds it in whole numbers, such as {@code 90s}, {@code
   * 2h} or {@code 0ms}. A duration with a fraction of a millisecond is printed in its ISO form, as
   * the unit would round it.
   */
  private static String duration(final Duration duration) {
    if (duration.getNano() % NANOS_PER_MILLI != 0) {
      return duration.toString();
    }
    final var millis = duration.toMillis();
    if (millis != 0) {
      for (final var unit : WHOLE_DURATION_UNITS) {
        if (millis % unit.millis() == 0) {
          return millis / unit.millis() + unit.suffix();
        }
      }
    }
    return millis + "ms";
  }

  /** The name of an enum constant in kebab case, as it is written in a property. */
  private static String kebabCase(final String constantName) {
    return WORD_BOUNDARY
        .matcher(constantName)
        .replaceAll("$1-$2")
        .replace('_', '-')
        .toLowerCase(Locale.ROOT);
  }

  /**
   * The address as {@code scheme://host[:port]}, with {@code /****} for a path that is not empty or
   * {@code /}, so that the user information, the path and the query are never printed. The value is
   * masked when it is not an address with a scheme and a host, when its port is out of range, or
   * when it has an at sign that is not the one that ends the user information, as such a value
   * could be read differently by a client.
   */
  private static String address(final String value) {
    try {
      final var uri = new URI(value.strip());
      return isPrintableAddress(value, uri) ? schemeHostAndPort(uri) : MASKED;
    } catch (final URISyntaxException e) {
      return MASKED;
    }
  }

  private static boolean isPrintableAddress(final String value, final URI uri) {
    final var userInfoSeparators = uri.getRawUserInfo() == null ? 0 : 1;
    final var atSigns = value.chars().filter(character -> character == '@').count();
    return atSigns == userInfoSeparators
        && uri.getPort() <= MAX_PORT
        && uri.getScheme() != null
        && uri.getHost() != null;
  }

  private static String schemeHostAndPort(final URI uri) {
    final var port = uri.getPort() < 0 ? "" : ":" + uri.getPort();
    final var path = Objects.requireNonNullElse(uri.getRawPath(), "");
    final var printedPath = path.isEmpty() || path.equals("/") ? path : "/" + MASKED;
    return uri.getScheme() + "://" + uri.getHost() + port + printedPath;
  }

  private record DurationUnit(Duration length, String suffix) {

    long millis() {
      return length.toMillis();
    }
  }
}
