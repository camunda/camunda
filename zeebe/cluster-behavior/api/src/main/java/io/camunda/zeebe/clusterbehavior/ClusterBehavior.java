/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior;

import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;

/**
 * The cluster behavior: the capabilities that are enabled in a cluster, and the human-readable
 * behavior version that serves as a reference for them. It is immutable.
 *
 * <p>A capability is identified by its explicit ordinal (see {@link CapabilityCatalog}). The
 * enabled capabilities are represented by {@link #firstUnsupportedCapability()} and {@link
 * #capabilityBitmask()}:
 *
 * <ul>
 *   <li>Every ordinal below {@link #firstUnsupportedCapability()} is enabled. These are implied and
 *       not stored.
 *   <li>The other ordinals are stored as a bitmask of whole 64-bit words, starting at the word that
 *       contains {@link #firstUnsupportedCapability()}. The bits below it are set to one, and
 *       trailing zero words are dropped.
 * </ul>
 *
 * <p>This canonical form means that equal behaviors have identical fields. The other values ({@code
 * lastSupportedCapability}, {@code firstWord}, {@code lastWord}) are derived from these. A cluster
 * behavior keeps ordinals that the {@link CapabilityCatalog} of this binary does not list.
 *
 * <p>The behavior version is a semantic version without pre-release and build metadata (it is only
 * meaningful for a released version). It never decides which behavior a binary supports: capability
 * checks ({@link #isSuperset}) ignore it. It does order behaviors and tells which version's
 * behavior is committed, for example to refuse a rollback once a newer minor's behavior version is
 * committed. {@link #equals(Object)} and {@link #hashCode()} compare the set and the behavior
 * version, so two behaviors are equal exactly when {@link #compare} returns {@link
 * Comparison#EQUAL}. {@link #compare} uses the version only to order two behaviors that have the
 * same set. To check only the capabilities, use {@link #isSuperset}. {@link #UNKNOWN_VERSION}
 * stands for a version that is not known and orders before every known one.
 */
public final class ClusterBehavior {

  /** The behavior version of a set whose version is not known. */
  public static final SemanticVersion UNKNOWN_VERSION = new SemanticVersion(0, 0, 0, null, null);

  private static final ClusterBehavior EMPTY = new ClusterBehavior(0, new long[0], UNKNOWN_VERSION);

  private final int firstUnsupportedCapability;
  private final long[] capabilityBitmask;
  private final SemanticVersion behaviorVersion;
  private final int lastSupportedCapability;
  private final int firstWord;
  private final int lastWord;

  /**
   * Creates a cluster behavior from its stored fields, for decoders. The fields must be in the
   * canonical form described above and are not validated. Other callers use {@link #of} or {@link
   * #ofOrdinals}. The array is copied.
   */
  public ClusterBehavior(
      final int firstUnsupportedCapability,
      final long[] capabilityBitmask,
      final SemanticVersion behaviorVersion) {
    this.firstUnsupportedCapability = firstUnsupportedCapability;
    this.capabilityBitmask = capabilityBitmask.clone();
    this.behaviorVersion = behaviorVersion.withoutPreRelease();
    firstWord = firstUnsupportedCapability / Long.SIZE;
    lastWord = firstWord + capabilityBitmask.length - 1;
    if (capabilityBitmask.length == 0) {
      lastSupportedCapability = firstUnsupportedCapability - 1;
    } else {
      // the last word always has a bit set, so the highest one is in it
      final long highestWord = capabilityBitmask[capabilityBitmask.length - 1];
      lastSupportedCapability =
          lastWord * Long.SIZE + (Long.SIZE - 1 - Long.numberOfLeadingZeros(highestWord));
    }
  }

  /** The empty set, with an {@link #UNKNOWN_VERSION unknown} behavior version. */
  public static ClusterBehavior empty() {
    return EMPTY;
  }

  /** The set of the given catalog entries with the given behavior version. */
  public static ClusterBehavior of(
      final SemanticVersion behaviorVersion, final CapabilityCatalog... capabilities) {
    return ofOrdinals(
        behaviorVersion,
        Arrays.stream(capabilities).mapToInt(CapabilityCatalog::getValue).toArray());
  }

  /**
   * The set that this binary supports: every entry of its {@link CapabilityCatalog}, with the
   * version of the binary as behavior version, or {@link #UNKNOWN_VERSION} if that version can't be
   * parsed. Use it wherever the supported set of this binary is needed, so that all uses agree.
   */
  public static ClusterBehavior supportedByThisBinary() {
    return supportedBy(VersionUtil.getSemanticVersion());
  }

  /** The set that a binary of the given version supports, see {@link #supportedByThisBinary()}. */
  static ClusterBehavior supportedBy(final Optional<SemanticVersion> binaryVersion) {
    return of(binaryVersion.orElse(UNKNOWN_VERSION), CapabilityCatalog.values());
  }

  /**
   * The set of the given ordinals, in any order and with duplicates allowed, with the given
   * behavior version. It keeps ordinals that the catalog of this binary does not list.
   */
  public static ClusterBehavior ofOrdinals(
      final SemanticVersion behaviorVersion, final int... ordinals) {
    final int[] sorted = ordinals.clone();
    Arrays.sort(sorted);
    if (sorted.length > 0 && sorted[0] < 0) {
      throw new IllegalArgumentException("ordinal must not be negative: " + sorted[0]);
    }

    // first pass: the first unsupported ordinal is the first one missing from 0, 1, 2, ...
    int first = 0;
    for (final int ordinal : sorted) {
      if (ordinal == first) {
        first++;
      } else if (ordinal > first) {
        // a gap: first is missing, and duplicates (ordinal < first) are skipped
        break;
      }
    }
    final int last = sorted.length == 0 ? -1 : sorted[sorted.length - 1];

    // second pass: the words from the one that contains first up to the one of the last ordinal
    final int firstWord = first / Long.SIZE;
    final long[] words = new long[last < 0 ? 0 : last / Long.SIZE - firstWord + 1];
    if (words.length > 0) {
      words[0] = (1L << (first % Long.SIZE)) - 1;
    }
    for (final int ordinal : sorted) {
      if (ordinal > first) {
        words[ordinal / Long.SIZE - firstWord] |= 1L << (ordinal % Long.SIZE);
      }
    }
    return new ClusterBehavior(first, words, behaviorVersion);
  }

  /** The lowest ordinal not in the set; every lower one is in it. */
  public int firstUnsupportedCapability() {
    return firstUnsupportedCapability;
  }

  /** A copy of the stored words, from {@link #firstWord()} to {@link #lastWord()}. */
  public long[] capabilityBitmask() {
    return capabilityBitmask.clone();
  }

  /** The behavior version of the set, never null; pre-release and build metadata are not kept. */
  public SemanticVersion behaviorVersion() {
    return behaviorVersion;
  }

  /** The highest ordinal in the set, or -1 for the empty set. */
  public int lastSupportedCapability() {
    return lastSupportedCapability;
  }

  /** The index of the first stored word. */
  public int firstWord() {
    return firstWord;
  }

  /** The index of the last stored word. */
  public int lastWord() {
    return lastWord;
  }

  /** Whether the set contains the given capability. */
  public boolean isCapabilityEnabled(final CapabilityCatalog capability) {
    return isCapabilityEnabled(capability.getValue());
  }

  /**
   * Whether the set contains the given explicit ordinal.
   *
   * @param capability a non-negative ordinal, not {@link Enum#ordinal()}
   */
  public boolean isCapabilityEnabled(final int capability) {
    if (capability < 0) {
      throw new IllegalArgumentException("ordinal must not be negative: " + capability);
    }
    if (capability < firstUnsupportedCapability) {
      return true;
    }
    if (capability > lastSupportedCapability) {
      return false;
    }
    return (capabilityBitmask[capability / Long.SIZE - firstWord]
            & (1L << (capability % Long.SIZE)))
        != 0;
  }

  /**
   * Whether {@code supported} contains every capability of {@code enabled}. The behavior versions
   * are ignored, and ordinals that the catalog of this binary does not list count like any other.
   *
   * <p>It compares whole words of the canonical form: the words below the first stored one are all
   * ones and the words past the last stored one are zeros.
   *
   * <p>Examples, with each set written as its ordinals:
   *
   * <pre>
   * isSuperset({0, 1, 2, 5}, {0, 2})  == true   // every enabled ordinal is supported
   * isSuperset({0, 1, 2}, {0, 1, 2})  == true   // a set contains itself
   * isSuperset({0, 1, 2}, {})         == true   // any set contains the empty set
   * isSuperset({0, 1, 2}, {0, 3})     == false  // 3 is enabled but not supported
   * </pre>
   *
   * @param supported the set that has to contain the other one, for example the capabilities that
   *     this binary supports
   * @param enabled the set to look for in {@code supported}, for example the capabilities that the
   *     cluster has enabled
   * @return {@code true} if every ordinal of {@code enabled} is in {@code supported}, also when
   *     both sets are equal
   */
  public static boolean isSuperset(final ClusterBehavior supported, final ClusterBehavior enabled) {
    if (enabled.firstUnsupportedCapability > supported.firstUnsupportedCapability
        || enabled.lastSupportedCapability > supported.lastSupportedCapability) {
      return false;
    }

    // the enabled words before supported.firstWord are covered by the ordinals the supported set
    // implies; the first check makes the offset non-negative, and the second keeps the index into
    // the supported words within its stored words
    final int offset = supported.firstWord - enabled.firstWord;
    for (int j = offset; j < enabled.capabilityBitmask.length; j++) {
      if ((enabled.capabilityBitmask[j] & ~supported.capabilityBitmask[j - offset]) != 0) {
        return false;
      }
    }
    return true;
  }

  /**
   * The ordinals of {@code enabled} that {@code supported} lacks, in ascending order, at most
   * {@code limit} of them. With a positive limit, it is empty exactly when {@link #isSuperset
   * isSuperset(supported, enabled)} is {@code true}. Like {@link #isSuperset}, it ignores the
   * behavior versions, and counts ordinals that the catalog of this binary does not list.
   *
   * <p>The limit keeps the result small when {@code enabled} is not a set that a binary wrote, for
   * example a damaged view: it can stand for up to 2<sup>31</sup> ordinals, but takes a few bytes.
   *
   * <p>Examples, with each set written as its ordinals:
   *
   * <pre>
   * missing({0, 1, 2, 5}, {0, 2}, 10)  == []      // every enabled ordinal is supported
   * missing({0, 1, 2}, {0, 3, 7}, 10)  == [3, 7]  // 3 and 7 are enabled but not supported
   * missing({0, 1, 2}, {0, 3, 7}, 1)   == [3]     // only the first one, because of the limit
   * missing({}, {0, 1}, 10)            == [0, 1]  // the empty set lacks every enabled ordinal
   * </pre>
   *
   * @param supported the set that should contain the other one, for example the capabilities that
   *     this binary supports
   * @param enabled the set to look for in {@code supported}, for example the capabilities that the
   *     cluster has enabled
   * @param limit the most ordinals to return; must not be negative
   * @return the first {@code limit} ordinals of {@code enabled} that are not in {@code supported}
   */
  public static int[] missing(
      final ClusterBehavior supported, final ClusterBehavior enabled, final int limit) {
    // every ordinal below the first unsupported one is in the supported set
    return IntStream.rangeClosed(
            supported.firstUnsupportedCapability, enabled.lastSupportedCapability)
        .filter(
            ordinal ->
                enabled.isCapabilityEnabled(ordinal) && !supported.isCapabilityEnabled(ordinal))
        .limit(limit)
        .toArray();
  }

  /**
   * How {@code a} relates to {@code b}. The capability sets decide first: {@link
   * Comparison#GREATER} if the set of {@code a} is a strict superset of the set of {@code b},
   * {@link Comparison#LOWER} if it is a strict subset, and {@link Comparison#INCOMPARABLE} if
   * neither contains the other. Like {@link #isSuperset}, it counts ordinals that the catalog of
   * this binary does not list.
   *
   * <p>When both sets are the same, the behavior versions decide: the higher version is {@link
   * Comparison#GREATER}, the lower one is {@link Comparison#LOWER}, and the same version is {@link
   * Comparison#EQUAL}. So a behavior with the same set and a newer version, for example after a
   * patch upgrade that adds no capability, is greater and can replace the older one. The versions
   * are not compared when the sets differ, so a behavior with more capabilities stays greater even
   * if its version is lower (8.13.0 {0, 1} is lower than 8.12.3 {0, 1, 2}).
   *
   * <p>Do not use it to check whether a binary supports the enabled capabilities, for example in
   * the join guard or the self-check of a broker: a binary with a lower behavior version than the
   * cluster can still support every enabled capability, and must not be refused for that. Use
   * {@link #isSuperset} for such checks, which ignores the behavior versions.
   *
   * <p>Examples, with each set written as its ordinals and the behavior version in front:
   *
   * <pre>
   * compare(8.12.1 {0, 1, 2}, 8.12.1 {0, 1})  == GREATER       // a has 2 in addition
   * compare(8.12.1 {0, 1}, 8.12.1 {0, 1, 2})  == LOWER         // b has 2 in addition
   * compare(8.12.1 {0, 1}, 8.12.1 {1, 0})     == EQUAL         // the same set and version
   * compare(8.12.2 {0, 1}, 8.12.1 {0, 1})     == GREATER       // the same set, a is newer
   * compare(8.13.0 {0, 1}, 8.12.3 {0, 1, 2})  == LOWER         // the sets decide, not the versions
   * compare(8.12.1 {0, 1}, 8.12.1 {0, 2})     == INCOMPARABLE  // a has 1, which b lacks, and b has 2
   * </pre>
   *
   * @param a the behavior to classify, for example an enabled behavior that a broker received
   * @param b the behavior to classify it against, for example the enabled behavior the broker holds
   * @return how {@code a} relates to {@code b}; swapping the arguments turns {@link
   *     Comparison#GREATER} into {@link Comparison#LOWER} and the other way around, and keeps
   *     {@link Comparison#EQUAL} and {@link Comparison#INCOMPARABLE}
   */
  public static Comparison compare(final ClusterBehavior a, final ClusterBehavior b) {
    final boolean aContainsB = isSuperset(a, b);
    final boolean bContainsA = isSuperset(b, a);
    if (aContainsB && bContainsA) {
      final int versionOrder = a.behaviorVersion.compareTo(b.behaviorVersion);
      if (versionOrder > 0) {
        return Comparison.GREATER;
      } else if (versionOrder < 0) {
        return Comparison.LOWER;
      } else {
        return Comparison.EQUAL;
      }
    } else if (aContainsB) {
      return Comparison.GREATER;
    } else if (bContainsA) {
      return Comparison.LOWER;
    } else {
      return Comparison.INCOMPARABLE;
    }
  }

  @Override
  public boolean equals(final @Nullable Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof final ClusterBehavior that)) {
      return false;
    }
    return firstUnsupportedCapability == that.firstUnsupportedCapability
        && Arrays.equals(capabilityBitmask, that.capabilityBitmask)
        && behaviorVersion.equals(that.behaviorVersion);
  }

  @Override
  public int hashCode() {
    return Objects.hash(
        firstUnsupportedCapability, Arrays.hashCode(capabilityBitmask), behaviorVersion);
  }

  @Override
  public String toString() {
    return "ClusterBehavior{behaviorVersion="
        + behaviorVersion
        + ", firstUnsupportedCapability="
        + firstUnsupportedCapability
        + ", lastSupportedCapability="
        + lastSupportedCapability
        + "}";
  }

  /** The result of {@link #compare}: how {@code a} relates to {@code b}. */
  public enum Comparison {
    /**
     * {@code a} is a strict superset of {@code b}: it has every capability of b and more. Or both
     * have the same capabilities and {@code a} has the higher behavior version.
     */
    GREATER,
    /**
     * {@code a} is a strict subset of {@code b}: b has every capability of a and more. Or both have
     * the same capabilities and {@code a} has the lower behavior version.
     */
    LOWER,
    /** {@code a} and {@code b} have the same capabilities and the same behavior version. */
    EQUAL,
    /** Neither contains the other: each has a capability the other lacks. */
    INCOMPARABLE
  }
}
