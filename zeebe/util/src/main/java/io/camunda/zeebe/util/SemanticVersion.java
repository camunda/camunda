/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util;

import static java.util.Objects.requireNonNull;

import java.util.Comparator;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * A semantic version as specified by <a href="https://semver.org/">Semantic Versioning 2.0.0</a>.
 *
 * <p>Note that the implementation of {@link Comparable} is not consistent with {@link
 * Object#equals(Object)} because SemVer does not consider build metadata when comparing versions.
 */
public record SemanticVersion(
    int major, int minor, int patch, @Nullable String preRelease, @Nullable String buildMetadata)
    implements Comparable<SemanticVersion> {

  /**
   * Comparator for Camunda-style pre-release versions (e.g. {@code alpha1}, {@code alpha1-rc1},
   * {@code rc3}, {@code SNAPSHOT}) which splits identifiers on numeric boundaries so that {@code
   * alpha2 < alpha10}, and treats qualifiers like {@code -rcN} as lower precedence than the base
   * pre-release.
   *
   * <p>Note: this comparator is not SemVer 2.0.0 compliant for all possible pre-release forms; use
   * {@link #compareTo(SemanticVersion)} for strict SemVer ordering.
   */
  public static final Comparator<SemanticVersion> ALPHA_AND_RELEASE_CANDIDATE_COMPARATOR =
      new AlphaAndReleaseCandidateComparator();

  private static final ConcurrentHashMap<String, SemanticVersion> CACHE =
      new ConcurrentHashMap<>(16);

  /**
   * Matches a semver string as suggested by <a
   * href="https://semver.org/spec/v2.0.0.html#is-there-a-suggested-regular-expression-regex-to-check-a-semver-string">semver.org</a>,
   * except that each pre-release and build metadata identifier is matched as a plain character
   * class, and the leading-zero rule for numeric pre-release identifiers is checked in {@link
   * #hasValidPreReleaseIdentifiers(String)}.
   *
   * <p>The suggested regex nests one alternation per identifier, so the regex engine keeps a stack
   * frame for every nested repetition; a version with thousands of identifiers would overflow the
   * stack instead of being accepted or rejected. As an identifier can never contain a dot, the
   * repetitions can be possessive, which needs no additional stack.
   */
  private static final Pattern PATTERN =
      Pattern.compile(
          """
              ^(?<major>0|[1-9]\\d*)\
              \\.(?<minor>0|[1-9]\\d*)\
              \\.(?<patch>0|[1-9]\\d*)\
              (?:-(?<preRelease>[0-9a-zA-Z-]+(?:\\.[0-9a-zA-Z-]+)*+))?\
              (?:\\+(?<buildMetadata>[0-9a-zA-Z-]+(?:\\.[0-9a-zA-Z-]+)*+))?$""");

  public SemanticVersion {
    if (major < 0) {
      throw new IllegalArgumentException("Major version must be non-negative");
    }
    if (minor < 0) {
      throw new IllegalArgumentException("Minor version must be non-negative");
    }
    if (patch < 0) {
      throw new IllegalArgumentException("Patch version must be non-negative");
    }
  }

  public boolean isPreRelease() {
    return preRelease != null;
  }

  public String toMinorVersionString() {
    return major + "." + minor;
  }

  /**
   * @return this version with its pre-release/build-metadata suffix stripped (e.g. {@code
   *     8.10.0-SNAPSHOT} becomes {@code 8.10.0}), or this version unchanged if it has neither.
   */
  public SemanticVersion withoutPreRelease() {
    if (preRelease == null && buildMetadata == null) {
      return this;
    }
    return new SemanticVersion(major, minor, patch, null, null);
  }

  public static Optional<SemanticVersion> parse(final @Nullable String version) {
    if (version == null) {
      return Optional.empty();
    }

    return Optional.ofNullable(CACHE.computeIfAbsent(version, SemanticVersion::doParse));
  }

  /**
   * @return {@code version} stripped of any pre-release/build-metadata suffix, or the raw input
   *     unchanged if it can't be parsed as a semantic version.
   */
  public static String withoutPreReleaseSuffix(final String version) {
    return parse(version).map(sv -> sv.withoutPreRelease().toString()).orElse(version);
  }

  private static @Nullable SemanticVersion doParse(final String version) {
    final var matcher = PATTERN.matcher(version);
    if (!matcher.matches()) {
      return null;
    }

    final var preRelease = matcher.group("preRelease");
    if (preRelease != null && !hasValidPreReleaseIdentifiers(preRelease)) {
      return null;
    }

    final var major = Integer.parseInt(matcher.group("major"));
    final var minor = Integer.parseInt(matcher.group("minor"));
    final var patch = Integer.parseInt(matcher.group("patch"));
    final var buildMetadata = matcher.group("buildMetadata");
    return new SemanticVersion(major, minor, patch, preRelease, buildMetadata);
  }

  /**
   * @return whether every dot-separated numeric identifier of {@code preRelease} has no leading
   *     zero, i.e. {@code 0} or a non-zero digit followed by any digits, e.g. {@code alpha.1} is
   *     valid but {@code alpha.01} is not. Identifiers with letters or hyphens are always valid.
   */
  private static boolean hasValidPreReleaseIdentifiers(final String preRelease) {
    for (final var identifier : preRelease.split("\\.")) {
      if (isNumeric(identifier) && identifier.length() > 1 && identifier.charAt(0) == '0') {
        return false;
      }
    }
    return true;
  }

  @Override
  public int compareTo(final SemanticVersion other) {
    // Precedence is determined by the first difference when comparing each of these identifiers
    // from left to right as follows: Major, minor, and patch versions are always compared
    // numerically.
    if (major != other.major) {
      return Integer.compare(major, other.major);
    }
    if (minor != other.minor) {
      return Integer.compare(minor, other.minor);
    }
    if (patch != other.patch) {
      return Integer.compare(patch, other.patch);
    }
    return comparePreRelease(other);
  }

  private int comparePreRelease(final SemanticVersion other) {
    if (preRelease == null && other.preRelease == null) {
      return 0;
    } else if (preRelease != null && other.preRelease == null) {
      // A pre-release version has lower precedence than a normal version
      return -1;
    } else //noinspection ConstantValue -- makes this more readable
    if (preRelease == null && other.preRelease != null) {
      return 1;
    }

    final var preReleaseParts = requireNonNull(preRelease).split("\\.");
    final var otherPreReleaseParts = requireNonNull(other.preRelease).split("\\.");

    // Precedence for two pre-release versions with the same major, minor, and patch version MUST be
    // determined by comparing each dot separated identifier from left to right until a difference
    // is found.

    for (int i = 0; i < Math.min(preReleaseParts.length, otherPreReleaseParts.length); i++) {
      final var thisPart = preReleaseParts[i];
      final var otherPart = otherPreReleaseParts[i];

      if (isNumeric(thisPart) && isNumeric(otherPart)) {
        // Identifiers consisting of only digits are compared numerically.
        final var thisNumericPart = Integer.parseInt(thisPart);
        final var otherNumericPart = Integer.parseInt(otherPart);
        if (thisNumericPart != otherNumericPart) {
          return Integer.compare(thisNumericPart, otherNumericPart);
        }
      } else if (isNumeric(thisPart)) {
        // Numeric identifiers always have lower precedence than non-numeric identifiers.
        return -1;
      } else if (isNumeric(otherPart)) {
        return 1;
      } else {
        // Identifiers with letters or hyphens are compared lexically in ASCII sort order.
        final var comparison = thisPart.compareTo(otherPart);
        if (comparison != 0) {
          return comparison;
        }
      }
    }

    return Integer.compare(preReleaseParts.length, otherPreReleaseParts.length);
  }

  @Override
  public String toString() {
    final var version = major + "." + minor + "." + patch;
    if (preRelease != null) {
      return version + "-" + preRelease;
    }
    return version;
  }

  /** Whether the identifier is non-empty and consists only of digits. */
  static boolean isNumeric(final String identifier) {
    return !identifier.isEmpty() && identifier.chars().allMatch(Character::isDigit);
  }
}
