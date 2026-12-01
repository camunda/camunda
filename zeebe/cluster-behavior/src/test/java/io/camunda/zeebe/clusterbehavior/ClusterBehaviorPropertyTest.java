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
 * Checks the operations of {@link ClusterBehavior} against a naive set of ordinals. The generated
 * sets look like real ones: every ordinal up to a prefix, a few ordinals in the words after it, and
 * rarely one far above.
 */
final class ClusterBehaviorPropertyTest {

  private static final SemanticVersion V1 = new SemanticVersion(8, 11, 0, null, null);
  private static final SemanticVersion V2 = new SemanticVersion(8, 12, 0, null, null);

  @Property
  void shouldAgreeWithTheNaiveSupersetCheck(
      @ForAll("pairs") final Tuple2<Set<Integer>, Set<Integer>> pair) {
    // given the two sets with different versions
    final var supported = behavior(V1, pair.get1());
    final var enabled = behavior(V2, pair.get2());

    // when
    final boolean superset = ClusterBehavior.isSuperset(supported, enabled);

    // then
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
  void shouldAgreeWithTheNaiveComparison(
      @ForAll("pairs") final Tuple2<Set<Integer>, Set<Integer>> pair) {
    // given the two sets with different versions
    final var a = behavior(V1, pair.get1());
    final var b = behavior(V2, pair.get2());

    // when
    final var comparison = ClusterBehavior.compare(a, b);

    // then
    Statistics.label("comparison").collect(comparison);
    Statistics.label("comparison")
        .coverage(
            coverage -> {
              for (final var result : Comparison.values()) {
                coverage.check(result).percentage(p -> p >= 5);
              }
            });
    assertThat(comparison)
        .as("comparison of %s and %s", pair.get1(), pair.get2())
        .isEqualTo(naiveCompare(pair.get1(), pair.get2()));
  }

  @Property
  void shouldMirrorTheComparisonWhenTheSetsAreSwapped(
      @ForAll("pairs") final Tuple2<Set<Integer>, Set<Integer>> pair) {
    // given
    final var a = behavior(V1, pair.get1());
    final var b = behavior(V2, pair.get2());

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
        .as("comparison of %s and %s, swapped", pair.get1(), pair.get2())
        .isEqualTo(mirrored);
  }

  @Property
  void shouldCompareEqualExactlyWhenTheSetsAreEqual(
      @ForAll("pairs") final Tuple2<Set<Integer>, Set<Integer>> pair) {
    // given
    final var a = behavior(V1, pair.get1());
    final var b = behavior(V2, pair.get2());

    // when
    final var comparison = ClusterBehavior.compare(a, b);

    // then
    assertThat(comparison == Comparison.EQUAL)
        .as("comparison is EQUAL for %s and %s", pair.get1(), pair.get2())
        .isEqualTo(a.equals(b));
  }

  @Property
  void shouldBeEqualWhateverTheOrderOfTheOrdinalsAndTheVersion(
      @ForAll("setsInAnyOrder") final Tuple2<Set<Integer>, List<Integer>> setAndOrdinals) {
    // given the same ordinals in another order, with duplicates and another version
    final var set = behavior(V1, setAndOrdinals.get1());

    // when
    final var shuffled =
        ClusterBehavior.ofOrdinals(
            V2, setAndOrdinals.get2().stream().mapToInt(Integer::intValue).toArray());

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
    final var set = behavior(V1, ordinals);
    final Set<Integer> toggled =
        ordinals.contains(ordinal) ? without(ordinals, ordinal) : with(ordinals, ordinal);

    // when
    final var other = behavior(V1, toggled);

    // then
    assertThat(other).as("%s and %s", toggled, ordinals).isNotEqualTo(set);
    assertThat(set).as("%s and %s", ordinals, toggled).isNotEqualTo(other);
  }

  private static Comparison naiveCompare(final Set<Integer> a, final Set<Integer> b) {
    if (a.equals(b)) {
      return Comparison.EQUAL;
    }
    if (a.containsAll(b)) {
      return Comparison.GREATER;
    }
    if (b.containsAll(a)) {
      return Comparison.LOWER;
    }
    return Comparison.INCOMPARABLE;
  }

  private static ClusterBehavior behavior(final SemanticVersion version, final Set<Integer> set) {
    return ClusterBehavior.ofOrdinals(version, set.stream().mapToInt(Integer::intValue).toArray());
  }

  @Provide
  Arbitrary<Set<Integer>> ordinalSets() {
    // a prefix that ends on a word boundary leaves the first stored word without padding bits, or
    // no stored word at all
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
   * Pairs of sets: either drawn independently (mostly neither contains the other), or the second
   * derived from the first by adding or removing ordinals, so that one contains the other or both
   * are equal.
   */
  @Provide
  Arbitrary<Tuple2<Set<Integer>, Set<Integer>>> pairs() {
    final Arbitrary<Tuple2<Set<Integer>, Set<Integer>>> independent =
        Combinators.combine(ordinalSets(), ordinalSets()).as(Tuple::of);
    final Arbitrary<Tuple2<Set<Integer>, Set<Integer>>> derived =
        ordinalSets().flatMap(set -> derive(set).map(other -> Tuple.of(set, other)));
    return Arbitraries.oneOf(independent, derived);
  }

  /** A set and its ordinals in a random order, with some of them twice. */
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
   * A set and an ordinal to add or remove: one of its own, so that removing a far ordinal drops a
   * stored word, or any up to the far ordinals.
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
