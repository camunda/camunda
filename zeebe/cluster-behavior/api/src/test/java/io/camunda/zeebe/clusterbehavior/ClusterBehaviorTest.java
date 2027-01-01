/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior.Comparison;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import java.util.Optional;
import java.util.stream.IntStream;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class ClusterBehaviorTest {

  private static final SemanticVersion V1 = new SemanticVersion(8, 11, 0, null, null);
  private static final SemanticVersion V2 = new SemanticVersion(8, 12, 0, null, null);
  private static final int NO_LIMIT = Integer.MAX_VALUE;

  private static int[] range(final int fromInclusive, final int toExclusive) {
    return IntStream.range(fromInclusive, toExclusive).toArray();
  }

  private static ClusterBehavior behavior(
      final int major, final int minor, final int patch, final int... ordinals) {
    return ClusterBehavior.ofOrdinals(
        new SemanticVersion(major, minor, patch, null, null), ordinals);
  }

  private static void assertLowerThan(
      final SoftAssertions softly,
      final String description,
      final ClusterBehavior lower,
      final ClusterBehavior greater) {
    softly
        .assertThat(ClusterBehavior.compare(lower, greater))
        .as("%s, lower compared with greater", description)
        .isEqualTo(Comparison.LOWER);
    softly
        .assertThat(ClusterBehavior.compare(greater, lower))
        .as("%s, greater compared with lower", description)
        .isEqualTo(Comparison.GREATER);
  }

  private static int[] concat(final int[] a, final int... b) {
    return IntStream.concat(IntStream.of(a), IntStream.of(b)).toArray();
  }

  @Test
  void shouldNotChangeWhenTheGivenBitmaskChanges() {
    // given
    final long[] bitmask = {0b111, 1L << 6};
    final var behavior = new ClusterBehavior(3, bitmask, V1);

    // when
    bitmask[1] = 0;

    // then
    assertThat(behavior).isEqualTo(ClusterBehavior.ofOrdinals(V1, 0, 1, 2, 70));
  }

  @Test
  void shouldStoreTheSetFromTheWordOfTheFirstUnsupportedCapability() {
    // given every ordinal up to 145, then 148 and 150: 146 is the first unsupported one, in word 2
    // (ordinals 128 to 191)
    final int[] ordinals = concat(range(0, 146), 148, 150);

    // when
    final var behavior = ClusterBehavior.ofOrdinals(V1, ordinals);

    // then
    assertThat(behavior.firstUnsupportedCapability())
        .as("first unsupported capability, the first ordinal missing from the set")
        .isEqualTo(146);
    assertThat(behavior.lastSupportedCapability()).as("highest ordinal in the set").isEqualTo(150);
    assertThat(behavior.firstWord()).as("index of the first stored word").isEqualTo(2);
    assertThat(behavior.lastWord()).as("index of the last stored word").isEqualTo(2);
    // word 2: bits 0 to 17 (ordinals 128 to 145) are the padding ones, then 20 (148) and 22 (150)
    assertThat(behavior.capabilityBitmask())
        .as("stored words: padding ones below the first unsupported capability, then the set bits")
        .containsExactly(0b101_0011_1111_1111_1111_1111L);
    assertThat(behavior.behaviorVersion()).as("behavior version kept as given").isEqualTo(V1);
  }

  @Test
  void shouldBeEmptyWithAnUnknownVersion() {
    // when
    final var behavior = ClusterBehavior.empty();

    // then
    assertThat(behavior.firstUnsupportedCapability())
        .as("first unsupported capability of the empty set")
        .isZero();
    assertThat(behavior.lastSupportedCapability())
        .as("highest ordinal of the empty set, none")
        .isEqualTo(-1);
    assertThat(behavior.firstWord()).as("index of the first stored word").isZero();
    assertThat(behavior.lastWord()).as("index of the last stored word, none").isEqualTo(-1);
    assertThat(behavior.capabilityBitmask()).as("stored words of the empty set").isEmpty();
    assertThat(behavior.behaviorVersion())
        .as("behavior version of the empty set")
        .isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
  }

  @Test
  void shouldBuildTheEmptySetWithTheGivenVersion() {
    // when
    final var behavior = ClusterBehavior.of(V1);

    // then
    assertThat(behavior.behaviorVersion()).as("behavior version kept as given").isEqualTo(V1);
    assertThat(behavior.capabilityBitmask())
        .as("stored words of a set without capabilities")
        .isEmpty();
  }

  @Test
  void shouldSupportEveryCapabilityOfTheCatalog() {
    // when
    final var supported = ClusterBehavior.supportedBy(Optional.of(V1));

    // then
    assertThat(supported).isEqualTo(ClusterBehavior.of(V1, CapabilityCatalog.values()));
  }

  @Test
  void shouldUseTheReleaseOfTheBinaryVersionAsBehaviorVersion() {
    // given
    final var binaryVersion = new SemanticVersion(9, 1, 2, "alpha1", null);

    // when
    final var supported = ClusterBehavior.supportedBy(Optional.of(binaryVersion));

    // then
    assertThat(supported.behaviorVersion()).isEqualTo(new SemanticVersion(9, 1, 2, null, null));
  }

  @Test
  void shouldFallBackToTheUnknownVersionWhenTheBinaryVersionIsUnknown() {
    // when
    final var supported = ClusterBehavior.supportedBy(Optional.empty());

    // then
    assertThat(supported.behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
  }

  @Test
  void shouldSupportTheSetOfTheVersionOfThisBinary() {
    // given
    final var binaryVersion = VersionUtil.getSemanticVersion().orElseThrow();

    // when
    final var supported = ClusterBehavior.supportedByThisBinary();

    // then
    assertThat(supported).isEqualTo(ClusterBehavior.supportedBy(Optional.of(binaryVersion)));
  }

  @Test
  void shouldStoreNoWordWhenTheSetIsContiguousUpToAWordBoundary() {
    // when every ordinal of words 0 and 1 is in the set
    final var behavior = ClusterBehavior.ofOrdinals(V1, range(0, 128));

    // then
    assertThat(behavior.firstUnsupportedCapability())
        .as("first ordinal missing from the set, the next word boundary")
        .isEqualTo(128);
    assertThat(behavior.lastSupportedCapability()).as("highest ordinal in the set").isEqualTo(127);
    assertThat(behavior.firstWord())
        .as("index of the first stored word, past the last full word")
        .isEqualTo(2);
    assertThat(behavior.lastWord())
        .as("index of the last stored word, before the first one: no word")
        .isEqualTo(1);
    assertThat(behavior.capabilityBitmask())
        .as("stored words: none, every ordinal below 128 is implied")
        .isEmpty();
  }

  @Test
  void shouldStoreOneWordWhenTheSetHoldsOnlyOrdinalZero() {
    // when the highest ordinal is 0, the lowest that a set can have
    final var behavior = ClusterBehavior.ofOrdinals(V1, 0);

    // then
    assertThat(behavior.firstUnsupportedCapability())
        .as("first ordinal missing from the set")
        .isEqualTo(1);
    assertThat(behavior.lastWord()).as("index of the last stored word").isZero();
    assertThat(behavior.capabilityBitmask())
        .as("stored words: the padding one for ordinal 0")
        .containsExactly(1L);
    assertThat(behavior)
        .as("set that a decoder builds from the same stored fields")
        .isEqualTo(new ClusterBehavior(1, new long[] {1L}, V1));
  }

  @Test
  void shouldStoreTheWordsAfterAFirstWordThatStartsOnAWordBoundary() {
    // given
    final int[] ordinals = concat(range(0, 64), 66, 192);

    // when
    final var behavior = ClusterBehavior.ofOrdinals(V1, ordinals);

    // then
    assertThat(behavior.firstUnsupportedCapability())
        .as("first ordinal missing from the set, a word boundary")
        .isEqualTo(64);
    assertThat(behavior.capabilityBitmask())
        .as("stored words, the empty one in between kept")
        .containsExactly(0b100L, 0L, 1L);
    assertThat(IntStream.range(0, 300).filter(behavior::isCapabilityEnabled).toArray())
        .as("ordinals reported as enabled")
        .containsExactly(ordinals);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 128}) // the first stored word is 0, then 2
  void shouldCheckCapabilitiesAcrossWordsAndGaps(final int offset) {
    // given every ordinal below the offset, then offset + 0, 1, 2, 63 (the last bit of a word), 64,
    // 65, 127, 200 and 1000
    final int[] above =
        IntStream.of(0, 1, 2, 63, 64, 65, 127, 200, 1000).map(o -> offset + o).toArray();
    final int[] ordinals = concat(range(0, offset), above);

    // when
    final var behavior = ClusterBehavior.ofOrdinals(V1, ordinals);

    // then
    assertThat(behavior.firstUnsupportedCapability())
        .as("first ordinal missing from the set with offset %d", offset)
        .isEqualTo(offset + 3);
    assertThat(behavior.firstWord())
        .as("index of the first stored word with offset %d", offset)
        .isEqualTo(offset / 64);
    assertThat(behavior.lastWord())
        .as("index of the last stored word with offset %d", offset)
        .isEqualTo((offset + 1000) / 64);
    assertThat(IntStream.range(0, offset + 1100).filter(behavior::isCapabilityEnabled).toArray())
        .as("ordinals reported as enabled with offset %d", offset)
        .containsExactly(ordinals);
    assertThat(behavior.isCapabilityEnabled(100_000)).as("an ordinal far above the set").isFalse();
  }

  @Test
  void shouldBuildTheSameSetWhateverTheOrderAndDuplicates() {
    // given
    final var sorted = ClusterBehavior.ofOrdinals(V1, concat(range(0, 146), 148, 150));

    // when descending, with duplicates
    final int[] descending = IntStream.range(0, 146).map(i -> 145 - i).toArray();
    final var shuffled =
        ClusterBehavior.ofOrdinals(V1, concat(new int[] {150, 148, 150}, descending));

    // then
    assertThat(shuffled)
        .as("set built from a shuffled input with duplicates")
        .isEqualTo(sorted)
        .hasSameHashCodeAs(sorted);
  }

  @Test
  void shouldNotBeEqualToASetWithADifferentContent() {
    // when, then a different first unsupported ordinal with the same (empty) words
    assertThat(ClusterBehavior.empty())
        .as("different first unsupported capability, same (empty) words")
        .isNotEqualTo(ClusterBehavior.ofOrdinals(V1, range(0, 64)));
    // the same first unsupported ordinal with different words
    assertThat(ClusterBehavior.ofOrdinals(V1, 0, 2))
        .as("same first unsupported capability, different words")
        .isNotEqualTo(ClusterBehavior.ofOrdinals(V1, 0, 2, 3));
  }

  @Test
  void shouldCopyTheBitmask() {
    // given
    final var behavior = ClusterBehavior.ofOrdinals(V1, 0, 2);

    // when
    behavior.capabilityBitmask()[0] = 0;

    // then
    assertThat(behavior.capabilityBitmask())
        .as("stored words after changing the returned copy")
        .containsExactly(0b101L);
  }

  @Test
  void shouldNotBeEqualToASetWithADifferentVersion() {
    // when
    final var v1 = ClusterBehavior.ofOrdinals(V1, 0, 2);
    final var v2 = ClusterBehavior.ofOrdinals(V2, 0, 2);

    // then
    assertThat(v1).as("same ordinals and different versions").isNotEqualTo(v2);
    assertThat(v2).as("same ordinals and different versions, swapped").isNotEqualTo(v1);
  }

  @Test
  void shouldBeEqualToASetWithTheSameVersion() {
    // when the same ordinals in another order
    final var a = ClusterBehavior.ofOrdinals(V1, 0, 2);
    final var b = ClusterBehavior.ofOrdinals(V1, 2, 0);

    // then
    assertThat(a).as("same ordinals and same version").isEqualTo(b).hasSameHashCodeAs(b);
  }

  @Test
  void shouldBeEqualToItself() {
    // given
    final var behavior = ClusterBehavior.ofOrdinals(V1, 0, 2);

    // when, then
    assertThat(behavior).as("the same instance").isEqualTo(behavior);
  }

  @Test
  void shouldNotBeEqualToNullOrAnotherType() {
    // given
    final var behavior = ClusterBehavior.ofOrdinals(V1, 0, 2);

    // when, then
    assertThat(behavior).as("compared with null").isNotEqualTo(null);
    assertThat(behavior).as("compared with its own version").isNotEqualTo(V1);
  }

  @Test
  void shouldOnlyKeepTheReleaseOfTheVersion() {
    // when
    final var behavior =
        ClusterBehavior.ofOrdinals(new SemanticVersion(8, 11, 0, "alpha1", "build.5"), 0);

    // then
    assertThat(behavior.behaviorVersion())
        .as("behavior version without pre-release and build metadata")
        .isEqualTo(V1);
  }

  @Test
  void shouldContainTheEmptySet() {
    // given
    final var empty = ClusterBehavior.empty();
    final var nonEmpty = ClusterBehavior.ofOrdinals(V1, concat(range(0, 70), 100));

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.isSuperset(empty, empty))
              .as("the empty set contains the empty set")
              .isTrue();
          softly
              .assertThat(ClusterBehavior.isSuperset(nonEmpty, empty))
              .as("a non-empty set contains the empty set")
              .isTrue();
          softly
              .assertThat(ClusterBehavior.isSuperset(empty, nonEmpty))
              .as("the empty set does not contain a non-empty set")
              .isFalse();
        });
  }

  @Test
  void shouldNotContainASetWithAHigherFirstUnsupportedCapability() {
    // given the enabled set has ordinal 10, which the supported set lacks below its last ordinal
    final var supported = ClusterBehavior.ofOrdinals(V1, concat(range(0, 10), 20));
    final var enabled = ClusterBehavior.ofOrdinals(V1, range(0, 11));

    // when
    final boolean superset = ClusterBehavior.isSuperset(supported, enabled);

    // then
    assertThat(superset).as("supported set lacks ordinal 10 of the enabled set").isFalse();
  }

  @Test
  void shouldNotContainASetWithAHigherLastCapability() {
    // given the enabled set has ordinal 21, above everything in the supported set
    final var supported = ClusterBehavior.ofOrdinals(V1, concat(range(0, 10), 20));
    final var enabled = ClusterBehavior.ofOrdinals(V1, concat(range(0, 5), 21));

    // when
    final boolean superset = ClusterBehavior.isSuperset(supported, enabled);

    // then
    assertThat(superset).as("supported set lacks ordinal 21 of the enabled set").isFalse();
  }

  @Test
  void shouldCheckAGapInTheSameWord() {
    // given the supported set has gaps at 1 and 3
    final var supported = ClusterBehavior.ofOrdinals(V1, 0, 2, 4);

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(
                  ClusterBehavior.isSuperset(supported, ClusterBehavior.ofOrdinals(V1, 0, 2)))
              .as("enabled set without the gaps")
              .isTrue();
          softly
              .assertThat(
                  ClusterBehavior.isSuperset(supported, ClusterBehavior.ofOrdinals(V1, 0, 3)))
              .as("enabled set with ordinal 3, a gap of the supported set")
              .isFalse();
        });
  }

  @Test
  void shouldCompareSetsThatStartAtDifferentWords() {
    // given the supported set stores words 2 and 3 (first unsupported 130), the enabled sets store
    // words 0 to 2 (first unsupported 3)
    final var supported = ClusterBehavior.ofOrdinals(V1, concat(range(0, 130), 140, 200));
    final var contained = ClusterBehavior.ofOrdinals(V1, concat(range(0, 3), 5, 64, 129, 140));
    final var notContained = ClusterBehavior.ofOrdinals(V1, concat(range(0, 3), 5, 64, 141));

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.isSuperset(supported, contained))
              .as("enabled ordinals below 130 are implied, 140 is stored in the supported set")
              .isTrue();
          softly
              .assertThat(ClusterBehavior.isSuperset(supported, notContained))
              .as("enabled ordinal 141 is missing from the stored word 2 of the supported set")
              .isFalse();
        });
  }

  @Test
  void shouldCheckASupersetWhoseFirstUnsupportedCapabilityIsOnAWordBoundary() {
    // given every ordinal of words 0 and 1, and no stored word
    final var supported = ClusterBehavior.ofOrdinals(V1, range(0, 128));

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(
                  ClusterBehavior.isSuperset(
                      supported, ClusterBehavior.ofOrdinals(V1, concat(range(0, 64), 100))))
              .as("enabled set within the implied ordinals")
              .isTrue();
          softly
              .assertThat(
                  ClusterBehavior.isSuperset(
                      supported, ClusterBehavior.ofOrdinals(V1, concat(range(0, 64), 128))))
              .as("enabled ordinal 128, the first one past the supported set")
              .isFalse();
          softly
              .assertThat(
                  ClusterBehavior.isSuperset(
                      ClusterBehavior.ofOrdinals(V1, concat(range(0, 64), 100)), supported))
              .as("a set with gaps does not contain every ordinal up to 127")
              .isFalse();
        });
  }

  @Test
  void shouldCountUnknownOrdinalsInTheSupersetCheck() {
    // given ordinal 10_000, which no catalog lists
    final var withUnknown = ClusterBehavior.ofOrdinals(V1, concat(range(0, 5), 10_000));
    final var withoutUnknown = ClusterBehavior.ofOrdinals(V1, range(0, 5));

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(
                  ClusterBehavior.isSuperset(
                      withUnknown, ClusterBehavior.ofOrdinals(V1, 0, 10_000)))
              .as("a set with the unknown ordinal contains a set with it")
              .isTrue();
          softly
              .assertThat(ClusterBehavior.isSuperset(withoutUnknown, withUnknown))
              .as("a set without the unknown ordinal does not contain a set with it")
              .isFalse();
        });
  }

  @Test
  void shouldIgnoreTheVersionInTheSupersetCheck() {
    // given
    final var v1 = ClusterBehavior.ofOrdinals(V1, 0, 2);
    final var v2 = ClusterBehavior.ofOrdinals(V2, 0, 2);

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.isSuperset(v1, v2))
              .as("same ordinals, the version of the supported set is older")
              .isTrue();
          softly
              .assertThat(ClusterBehavior.isSuperset(v2, v1))
              .as("same ordinals, the version of the supported set is newer")
              .isTrue();
        });
  }

  @Test
  void shouldMissNothingWhenTheSupportedSetContainsTheEnabledSet() {
    // given
    final var supported = ClusterBehavior.ofOrdinals(V1, 0, 1, 2, 5);

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(
                  ClusterBehavior.missing(
                      supported, ClusterBehavior.ofOrdinals(V1, 0, 5), NO_LIMIT))
              .as("a subset of the supported set")
              .isEmpty();
          softly
              .assertThat(ClusterBehavior.missing(supported, supported, NO_LIMIT))
              .as("the supported set itself")
              .isEmpty();
          softly
              .assertThat(ClusterBehavior.missing(supported, ClusterBehavior.empty(), NO_LIMIT))
              .as("the empty set")
              .isEmpty();
          softly
              .assertThat(
                  ClusterBehavior.missing(
                      supported, ClusterBehavior.ofOrdinals(V2, 0, 1, 2, 5), NO_LIMIT))
              .as("the same ordinals with a newer version")
              .isEmpty();
        });
  }

  @Test
  void shouldListTheMissingOrdinalsInAscendingOrder() {
    // given the enabled set has 3, 4 and 10_000, which the supported set lacks, and no catalog
    // lists 10_000
    final var supported = ClusterBehavior.ofOrdinals(V1, 0, 1, 2, 5);
    final var enabled = ClusterBehavior.ofOrdinals(V1, 10_000, 4, 0, 5, 3);

    // when
    final var missing = ClusterBehavior.missing(supported, enabled, NO_LIMIT);

    // then
    assertThat(missing).containsExactly(3, 4, 10_000);
  }

  @Test
  void shouldListTheMissingOrdinalsAcrossWords() {
    // given the supported set implies 0 to 129 and stores 140 and 200, the enabled set implies 0
    // to 141 and stores 300
    final var supported = ClusterBehavior.ofOrdinals(V1, concat(range(0, 130), 140, 200));
    final var enabled = ClusterBehavior.ofOrdinals(V1, concat(range(0, 142), 300));

    // when
    final var missing = ClusterBehavior.missing(supported, enabled, NO_LIMIT);

    // then
    assertThat(missing).containsExactly(concat(range(130, 140), 141, 300));
  }

  @Test
  void shouldMissEveryEnabledOrdinalWhenNothingIsSupported() {
    // given
    final var enabled = ClusterBehavior.ofOrdinals(V1, 0, 1, 5);

    // when
    final var missing = ClusterBehavior.missing(ClusterBehavior.empty(), enabled, NO_LIMIT);

    // then
    assertThat(missing).containsExactly(0, 1, 5);
  }

  @Test
  void shouldListOnlyTheFirstMissingOrdinalsUpToTheLimit() {
    // given a damaged set that stands for the ordinals 0 to 99_999_999
    final var supported = ClusterBehavior.ofOrdinals(V1, 0, 1, 2);
    final var enabled = new ClusterBehavior(100_000_000, new long[0], V1);

    // when
    final var missing = ClusterBehavior.missing(supported, enabled, 3);

    // then
    assertThat(missing).containsExactly(3, 4, 5);
  }

  @Test
  void shouldCompareTwoSets() {
    // given
    final int[] ordinals = concat(range(0, 70), 100);
    final var set = ClusterBehavior.ofOrdinals(V1, ordinals);
    final var superset = ClusterBehavior.ofOrdinals(V1, concat(ordinals, 200));
    final var other = ClusterBehavior.ofOrdinals(V1, concat(range(0, 70), 101));

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.compare(superset, set))
              .as("first set has every ordinal of the second and 200")
              .isEqualTo(Comparison.GREATER);
          softly
              .assertThat(ClusterBehavior.compare(set, superset))
              .as("second set has every ordinal of the first and 200")
              .isEqualTo(Comparison.LOWER);
          softly
              .assertThat(ClusterBehavior.compare(set, ClusterBehavior.ofOrdinals(V1, ordinals)))
              .as("same ordinals")
              .isEqualTo(Comparison.EQUAL);
          softly
              .assertThat(ClusterBehavior.compare(set, other))
              .as("first set has 100, second set has 101")
              .isEqualTo(Comparison.INCOMPARABLE);
        });
  }

  @Test
  void shouldCompareWithTheEmptySet() {
    // given
    final var empty = ClusterBehavior.empty();
    final var nonEmpty = ClusterBehavior.ofOrdinals(V1, 0, 2);

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.compare(empty, empty))
              .as("the empty set compared with itself")
              .isEqualTo(Comparison.EQUAL);
          softly
              .assertThat(ClusterBehavior.compare(nonEmpty, empty))
              .as("a non-empty set compared with the empty set")
              .isEqualTo(Comparison.GREATER);
          softly
              .assertThat(ClusterBehavior.compare(empty, nonEmpty))
              .as("the empty set compared with a non-empty set")
              .isEqualTo(Comparison.LOWER);
        });
  }

  @Test
  void shouldOrderBehaviorsWithTheSameSetByVersion() {
    // given the same set with two versions
    final var older = ClusterBehavior.ofOrdinals(V1, 0, 2);
    final var newer = ClusterBehavior.ofOrdinals(V2, 0, 2);

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.compare(newer, older))
              .as("same set, the first version is newer")
              .isEqualTo(Comparison.GREATER);
          softly
              .assertThat(ClusterBehavior.compare(older, newer))
              .as("same set, the first version is older")
              .isEqualTo(Comparison.LOWER);
        });
  }

  @Test
  void shouldBeEqualWhenTheSetAndTheVersionAreTheSame() {
    // given the same ordinals in another order
    final var a = ClusterBehavior.ofOrdinals(V1, 0, 2);
    final var b = ClusterBehavior.ofOrdinals(V1, 2, 0);

    // when
    final var comparison = ClusterBehavior.compare(a, b);

    // then
    assertThat(comparison).as("same set and same version").isEqualTo(Comparison.EQUAL);
  }

  @Test
  void shouldOrderAKnownVersionAfterAnUnknownVersion() {
    // given
    final var unknown = ClusterBehavior.ofOrdinals(ClusterBehavior.UNKNOWN_VERSION, 0, 2);
    final var known = ClusterBehavior.ofOrdinals(V1, 0, 2);

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.compare(known, unknown))
              .as("same set, only the first version is known")
              .isEqualTo(Comparison.GREATER);
          softly
              .assertThat(ClusterBehavior.compare(unknown, known))
              .as("same set, only the second version is known")
              .isEqualTo(Comparison.LOWER);
          softly
              .assertThat(ClusterBehavior.compare(unknown, unknown))
              .as("same set, both versions are unknown")
              .isEqualTo(Comparison.EQUAL);
        });
  }

  @Test
  void shouldOrderTheEmptyBehaviorBeforeTheOneOfAFreshCluster() {
    // given a fresh cluster whose version is known and which has no capability, and the empty
    // behavior with an unknown version
    final var fresh = ClusterBehavior.of(V1);
    final var empty = ClusterBehavior.empty();

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.compare(fresh, empty))
              .as("both have no capability, only the first version is known")
              .isEqualTo(Comparison.GREATER);
          softly
              .assertThat(ClusterBehavior.compare(empty, fresh))
              .as("both have no capability, only the second version is known")
              .isEqualTo(Comparison.LOWER);
        });
  }

  @Test
  void shouldNotLetTheVersionBreakAnIncomparableTie() {
    // given sets that each have a capability the other lacks, with different versions
    final var newer = behavior(8, 13, 0, 1, 2);
    final var older = behavior(8, 12, 1, 1, 3);

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.compare(newer, older))
              .as("the first has the newer version")
              .isEqualTo(Comparison.INCOMPARABLE);
          softly
              .assertThat(ClusterBehavior.compare(older, newer))
              .as("the first has the older version")
              .isEqualTo(Comparison.INCOMPARABLE);
        });
  }

  @Test
  void shouldOrderBehaviorsByTheirSetsAndThenByTheirVersions() {
    // given the orderings of the proposal, each as an older and a newer behavior
    final var a1 = behavior(8, 12, 1, 1, 2, 3);
    final var a2 = behavior(8, 13, 1, 1, 2, 3, 4);
    final var b1 = behavior(8, 12, 0, 1, 2);
    final var b2 = behavior(8, 12, 1, 1, 2, 3);
    final var c1 = behavior(8, 12, 1, 1, 2, 3);
    final var c2 = behavior(8, 12, 2, 1, 2, 3);
    final var d1 = behavior(8, 12, 1, 1, 2, 3);
    final var d2 = behavior(8, 13, 0, 1, 2, 3);
    // edge case: 8.12.3 has capability 4, which 8.13.0 lacks. An upgrade from 8.13.0 to 8.12.3 is
    // theoretically possible, and the set decides, so 8.12.3 is greater although its version is
    // lower
    final var e1 = behavior(8, 13, 0, 1, 2, 3);
    final var e2 = behavior(8, 12, 3, 1, 2, 3, 4);

    // when, then
    assertSoftly(
        softly -> {
          assertLowerThan(softly, "a: the set grows with a new minor", a1, a2);
          assertLowerThan(softly, "b: the set grows with a patch", b1, b2);
          assertLowerThan(softly, "c: same set, newer patch", c1, c2);
          assertLowerThan(softly, "d: same set, newer minor", d1, d2);
          assertLowerThan(softly, "e: the set decides, not the older minor", e1, e2);
        });
  }

  @Test
  void shouldCountUnknownOrdinalsInTheComparison() {
    // given ordinal 10_000, which no catalog lists
    final int[] ordinals = concat(range(0, 70), 100);
    final var set = ClusterBehavior.ofOrdinals(V1, ordinals);
    final var withUnknown = ClusterBehavior.ofOrdinals(V1, concat(ordinals, 10_000));
    final var withOther = ClusterBehavior.ofOrdinals(V1, concat(ordinals, 200));

    // when, then
    assertSoftly(
        softly -> {
          softly
              .assertThat(ClusterBehavior.compare(withUnknown, set))
              .as("the unknown ordinal makes the set greater")
              .isEqualTo(Comparison.GREATER);
          softly
              .assertThat(ClusterBehavior.compare(withUnknown, withOther))
              .as("the unknown ordinal against ordinal 200")
              .isEqualTo(Comparison.INCOMPARABLE);
        });
  }

  @Test
  void shouldRejectANegativeOrdinalInTheFactory() {
    // when, then
    assertThatThrownBy(() -> ClusterBehavior.ofOrdinals(V1, 0, -1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRejectANegativeOrdinalInTheCapabilityCheck() {
    // when, then
    assertThatThrownBy(() -> ClusterBehavior.empty().isCapabilityEnabled(-1))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
