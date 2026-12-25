/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.clusterbehavior;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior.Comparison;
import io.camunda.zeebe.util.SemanticVersion;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.IntStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import net.jqwik.api.Tuple.Tuple2;
import net.jqwik.api.statistics.Statistics;

/**
 * Checks the operations of {@link ClusterBehavior} against a naive set of ordinals ({@code
 * Set<Integer>}), whose {@code containsAll}, {@code removeAll} and {@code equals} are obviously
 * right.
 *
 * <p>jqwik runs each {@link Property} method about 1000 times with new generated values.
 * {@code @ForAll("pairs")} takes them from the {@link Provide} method {@code pairs}, which returns
 * an {@link Arbitrary}: a description of how to generate a value, not a value.
 *
 * <p>The data:
 *
 * <ul>
 *   <li>{@link #ordinalSets()}: one set shaped like a real cluster behavior, e.g. {@code {0..41,
 *       45, 130}}. The other generators start from it.
 *   <li>{@link #pairs()}: two sets, for the superset check, the missing ordinals and the
 *       comparison.
 *   <li>{@link #versionPairs()}: two behavior versions, for the comparison of equal sets.
 *   <li>{@link #setsInAnyOrder()}: a set and its ordinals as a shuffled list, for equality.
 *   <li>{@link #setsWithAnOrdinal()}: a set and an ordinal to add or remove, for inequality.
 * </ul>
 */
final class ClusterBehaviorPropertyTest {

  // patch versions of one release, which may enable different capabilities in either direction
  private static final SemanticVersion V1 = new SemanticVersion(8, 11, 0, null, null);
  private static final SemanticVersion V2 = new SemanticVersion(8, 11, 1, null, null);
  private static final int NO_LIMIT = Integer.MAX_VALUE;

  @Property
  void shouldAgreeWithTheNaiveSupersetCheck(
      @ForAll("pairs") final Tuple2<Set<Integer>, Set<Integer>> pair) {
    // given the two sets with different versions
    final var supported = ofOrdinalSet(V1, pair.get1());
    final var enabled = ofOrdinalSet(V2, pair.get2());

    // when
    final boolean superset = ClusterBehavior.isSuperset(supported, enabled);

    // then: both results occur in at least 20% of the tries, or the generators test one side only
    Statistics.label("superset").collect(superset);
    Statistics.label("superset")
        .coverage(
            coverage -> {
              coverage.check(true).percentage(p -> p >= 20);
              coverage.check(false).percentage(p -> p >= 20);
            });
    assertThat(superset)
        .as("superset of %s and %s", pair.get1(), pair.get2())
        .isEqualTo(pair.get1().containsAll(pair.get2()));
  }

  @Property
  void shouldAgreeWithTheNaiveDifference(
      @ForAll("pairs") final Tuple2<Set<Integer>, Set<Integer>> pair) {
    // given the two sets with different versions
    final var supported = ofOrdinalSet(V1, pair.get1());
    final var enabled = ofOrdinalSet(V2, pair.get2());

    // when
    final int[] missing = ClusterBehavior.missing(supported, enabled, NO_LIMIT);

    // then
    final var naiveMissing = new TreeSet<>(pair.get2());
    naiveMissing.removeAll(pair.get1());
    assertThat(missing)
        .as("ordinals of %s missing from %s", pair.get2(), pair.get1())
        .containsExactly(naiveMissing.stream().mapToInt(Integer::intValue).toArray());
  }

  @Property
  void shouldAgreeWithTheNaiveComparison(
      @ForAll("pairs") final Tuple2<Set<Integer>, Set<Integer>> pair,
      @ForAll("versionPairs") final Tuple2<SemanticVersion, SemanticVersion> versions) {
    // given the two sets with their versions
    final var a = ofOrdinalSet(versions.get1(), pair.get1());
    final var b = ofOrdinalSet(versions.get2(), pair.get2());

    // when
    final var comparison = ClusterBehavior.compare(a, b);

    // then: each of the four results occurs in at least 5% of the tries, or one goes untested
    Statistics.label("comparison").collect(comparison);
    Statistics.label("comparison")
        .coverage(
            coverage -> {
              for (final var result : Comparison.values()) {
                coverage.check(result).percentage(p -> p >= 5);
              }
            });
    assertThat(comparison)
        .as(
            "comparison of %s %s and %s %s",
            versions.get1(), pair.get1(), versions.get2(), pair.get2())
        .isEqualTo(naiveCompare(pair.get1(), versions.get1(), pair.get2(), versions.get2()));
  }

  @Property
  void shouldMirrorTheComparisonWhenTheSetsAreSwapped(
      @ForAll("pairs") final Tuple2<Set<Integer>, Set<Integer>> pair,
      @ForAll("versionPairs") final Tuple2<SemanticVersion, SemanticVersion> versions) {
    // given
    final var a = ofOrdinalSet(versions.get1(), pair.get1());
    final var b = ofOrdinalSet(versions.get2(), pair.get2());

    // when
    final var forward = ClusterBehavior.compare(a, b);
    final var backward = ClusterBehavior.compare(b, a);

    // then
    final var mirrored =
        switch (forward) {
          case GREATER -> Comparison.LOWER;
          case LOWER -> Comparison.GREATER;
          case EQUAL, INCOMPARABLE -> forward;
        };
    assertThat(backward)
        .as(
            "comparison of %s %s and %s %s, swapped",
            versions.get1(), pair.get1(), versions.get2(), pair.get2())
        .isEqualTo(mirrored);
  }

  @Property
  void shouldBeEqualExactlyWhenTheComparisonIsEqual(
      @ForAll("pairs") final Tuple2<Set<Integer>, Set<Integer>> pair,
      @ForAll("versionPairs") final Tuple2<SemanticVersion, SemanticVersion> versions) {
    // given
    final var a = ofOrdinalSet(versions.get1(), pair.get1());
    final var b = ofOrdinalSet(versions.get2(), pair.get2());

    // when
    final boolean equal = a.equals(b);
    final var comparison = ClusterBehavior.compare(a, b);

    // then
    assertThat(equal)
        .as(
            "equals of %s %s and %s %s, compared as %s",
            versions.get1(), pair.get1(), versions.get2(), pair.get2(), comparison)
        .isEqualTo(comparison == Comparison.EQUAL);
    if (equal) {
      assertThat(a).as("equal behaviors").hasSameHashCodeAs(b);
    }
  }

  @Property
  void shouldBeEqualWhateverTheOrderOfTheOrdinals(
      @ForAll("setsInAnyOrder") final Tuple2<Set<Integer>, List<Integer>> setAndOrdinals) {
    // given the same ordinals in another order, with duplicates
    final var set = ofOrdinalSet(V1, setAndOrdinals.get1());

    // when
    final var shuffled =
        ClusterBehavior.ofOrdinals(
            V1, setAndOrdinals.get2().stream().mapToInt(Integer::intValue).toArray());

    // then
    assertThat(shuffled)
        .as("set built from %s", setAndOrdinals.get2())
        .isEqualTo(set)
        .hasSameHashCodeAs(set);
  }

  @Property
  void shouldNotBeEqualWhenOneOrdinalDiffers(
      @ForAll("setsWithAnOrdinal") final Tuple2<Set<Integer>, Integer> setAndOrdinal) {
    // given the set with the ordinal added or removed
    final Set<Integer> ordinals = setAndOrdinal.get1();
    final int ordinal = setAndOrdinal.get2();
    final var set = ofOrdinalSet(V1, ordinals);
    final Set<Integer> toggled =
        ordinals.contains(ordinal) ? without(ordinals, ordinal) : with(ordinals, ordinal);

    // when
    final var other = ofOrdinalSet(V1, toggled);

    // then
    assertThat(other).as("%s and %s", toggled, ordinals).isNotEqualTo(set);
    assertThat(set).as("%s and %s", ordinals, toggled).isNotEqualTo(other);
  }

  private static Comparison naiveCompare(
      final Set<Integer> a,
      final SemanticVersion versionA,
      final Set<Integer> b,
      final SemanticVersion versionB) {
    if (a.equals(b)) {
      // the same set: the versions decide
      final int versionOrder = versionA.compareTo(versionB);
      if (versionOrder == 0) {
        return Comparison.EQUAL;
      }
      return versionOrder > 0 ? Comparison.GREATER : Comparison.LOWER;
    }
    if (a.containsAll(b)) {
      return Comparison.GREATER;
    }
    if (b.containsAll(a)) {
      return Comparison.LOWER;
    }
    return Comparison.INCOMPARABLE;
  }

  private static ClusterBehavior ofOrdinalSet(
      final SemanticVersion version, final Set<Integer> ordinals) {
    return ClusterBehavior.ofOrdinals(
        version, ordinals.stream().mapToInt(Integer::intValue).toArray());
  }

  /**
   * Sets of ordinals shaped like real cluster behaviors, which are mostly a long prefix of the
   * catalog with a few exceptions. Each set is the union of three random parts:
   *
   * <ul>
   *   <li>a prefix: every ordinal below a random length from 0 to 200, and in one of five sets
   *       exactly 64, 128 or 192, so that the first unsupported capability is on a word boundary;
   *   <li>up to 8 ordinals from 0 to 320 (those inside the prefix change nothing): the gaps and
   *       exceptions in the first words after the prefix;
   *   <li>in one of ten sets, one far ordinal from 321 to 5000, many words away.
   * </ul>
   *
   * <p>Examples: {@code {}}, {@code {0..63}}, {@code {0..41, 45, 130}}, {@code {0..127, 4200}}.
   */
  @Provide
  Arbitrary<Set<Integer>> ordinalSets() {
    final Arbitrary<Integer> prefix =
        Arbitraries.frequencyOf(
            Tuple.of(4, Arbitraries.integers().between(0, 200)),
            Tuple.of(1, Arbitraries.of(64, 128, 192)));
    final Arbitrary<Set<Integer>> nearby =
        Arbitraries.integers().between(0, 320).set().ofMaxSize(8);
    final Arbitrary<Set<Integer>> far =
        Arbitraries.frequencyOf(
            Tuple.of(9, Arbitraries.just(Set.<Integer>of())),
            Tuple.of(1, Arbitraries.integers().between(321, 5_000).map(Set::of)));
    return Combinators.combine(prefix, nearby, far)
        .as(
            (length, nearbyOrdinals, farOrdinals) -> {
              final Set<Integer> set = new HashSet<>();
              IntStream.range(0, length).forEach(set::add);
              set.addAll(nearbyOrdinals);
              set.addAll(farOrdinals);
              return set;
            });
  }

  /**
   * Pairs of sets, half of them in each of two ways:
   *
   * <ul>
   *   <li>two independent sets, e.g. {@code ({0..41, 45}, {0..99, 130})}: mostly neither contains
   *       the other, sometimes one prefix contains the other;
   *   <li>a set and a copy of it with one change (see {@link #derive}), e.g. {@code ({0..41, 45},
   *       {0..41, 45, 300})}: one contains the other, or both are equal.
   * </ul>
   *
   * <p>Independent sets alone would almost never be equal or contain each other, so {@code
   * GREATER}, {@code LOWER} and {@code EQUAL} would hardly be tested.
   */
  @Provide
  Arbitrary<Tuple2<Set<Integer>, Set<Integer>>> pairs() {
    final Arbitrary<Tuple2<Set<Integer>, Set<Integer>>> independent =
        Combinators.combine(ordinalSets(), ordinalSets()).as(Tuple::of);
    final Arbitrary<Tuple2<Set<Integer>, Set<Integer>>> derived =
        ordinalSets().flatMap(set -> derive(set).map(other -> Tuple.of(set, other)));
    return Arbitraries.oneOf(independent, derived);
  }

  /**
   * Two behavior versions out of four (unknown, 8.12.0, 8.12.1, 8.13.0): a pair of the same version
   * in two of three tries, and otherwise a random pair, so that the same version is drawn in about
   * three of four tries and equal sets are often equal in the version too.
   */
  @Provide
  Arbitrary<Tuple2<SemanticVersion, SemanticVersion>> versionPairs() {
    final Arbitrary<SemanticVersion> version =
        Arbitraries.of(
            ClusterBehavior.UNKNOWN_VERSION,
            new SemanticVersion(8, 12, 0, null, null),
            new SemanticVersion(8, 12, 1, null, null),
            new SemanticVersion(8, 13, 0, null, null));
    final Arbitrary<Tuple2<SemanticVersion, SemanticVersion>> same =
        version.map(v -> Tuple.of(v, v));
    final Arbitrary<Tuple2<SemanticVersion, SemanticVersion>> any =
        Combinators.combine(version, version).as(Tuple::of);
    return Arbitraries.frequencyOf(Tuple.of(2, same), Tuple.of(1, any));
  }

  /**
   * A set and the same ordinals as a list in a random order, with up to three of them twice, e.g.
   * {@code ({0, 1, 2, 70}, [70, 1, 0, 2, 0, 1])}.
   */
  @Provide
  Arbitrary<Tuple2<Set<Integer>, List<Integer>>> setsInAnyOrder() {
    return ordinalSets()
        .flatMap(
            set -> {
              final List<Integer> ordinals = new ArrayList<>(set);
              set.stream().limit(3).forEach(ordinals::add);
              return Arbitraries.shuffle(ordinals).map(shuffled -> Tuple.of(set, shuffled));
            });
  }

  /**
   * A set and an ordinal to add or remove: either one of its own, so that removing a far ordinal
   * drops a stored word, or any from 0 to 5000. E.g. {@code ({0..41, 45, 4200}, 4200)} or {@code
   * ({0..41, 45}, 77)}.
   */
  @Provide
  Arbitrary<Tuple2<Set<Integer>, Integer>> setsWithAnOrdinal() {
    return ordinalSets()
        .flatMap(
            set -> {
              final Arbitrary<Integer> anyOrdinal = Arbitraries.integers().between(0, 5_000);
              final Arbitrary<Integer> ordinal =
                  set.isEmpty() ? anyOrdinal : Arbitraries.oneOf(Arbitraries.of(set), anyOrdinal);
              return ordinal.map(o -> Tuple.of(set, o));
            });
  }

  /**
   * A copy of the set with one random change, each equally likely: none ({@code EQUAL}), one
   * ordinal from 0 to 330 added (a superset, or the same set if it was already in), one of its
   * ordinals removed (a subset), or both (mostly incomparable).
   */
  private static Arbitrary<Set<Integer>> derive(final Set<Integer> set) {
    final Arbitrary<Integer> ordinal = Arbitraries.integers().between(0, 330);
    final Arbitrary<Set<Integer>> same = Arbitraries.just(new HashSet<>(set));
    final Arbitrary<Set<Integer>> added = ordinal.map(o -> with(set, o));
    if (set.isEmpty()) {
      return Arbitraries.oneOf(same, added);
    }
    final Arbitrary<Set<Integer>> removed = Arbitraries.of(set).map(o -> without(set, o));
    final Arbitrary<Set<Integer>> swapped =
        Combinators.combine(Arbitraries.of(set), ordinal)
            .as((removedOrdinal, addedOrdinal) -> with(without(set, removedOrdinal), addedOrdinal));
    return Arbitraries.oneOf(same, added, removed, swapped);
  }

  private static Set<Integer> with(final Set<Integer> set, final int ordinal) {
    final Set<Integer> copy = new HashSet<>(set);
    copy.add(ordinal);
    return copy;
  }

  private static Set<Integer> without(final Set<Integer> set, final int ordinal) {
    final Set<Integer> copy = new HashSet<>(set);
    copy.remove(ordinal);
    return copy;
  }
}
