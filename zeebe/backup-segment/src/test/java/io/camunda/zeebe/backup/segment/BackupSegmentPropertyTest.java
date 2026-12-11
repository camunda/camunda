/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;

final class BackupSegmentPropertyTest {

  @Property(tries = 60)
  void shouldRoundTripArbitraryJournals(
      @ForAll @Size(min = 1, max = 30) final List<@IntRange(min = 0, max = 4) Integer> counts,
      @ForAll @IntRange(min = 1, max = 5_000) final int maxFrameBytes,
      @ForAll final boolean rollup)
      throws IOException {
    // given
    final var journal = TestJournals.journal(counts, 1, 1);
    final var level = rollup ? BackupSegmentLevel.ROLLUP : BackupSegmentLevel.BROKER;

    // when
    final var object = TestJournals.write(journal, level, maxFrameBytes);
    final var footer = BackupSegmentFooter.decode(object);
    final var all = BackupSegment.readAll(new ByteArrayInputStream(object), footer);
    final var segment = BackupSegment.open(object.length, range(object));

    // then
    assertThat(all).isEqualTo(journal);
    assertThat(segment.footer()).isEqualTo(footer);
    assertThat(segment.logId()).isEqualTo(TestJournals.LOG_ID);
    assertThat(footer.historyId()).isEqualTo(TestJournals.HISTORY);
    assertThat(footer.indices()).isEqualTo(new IndexRange(1, journal.size()));
    assertThat(footer.level()).isEqualTo(level);

    final int totalRecords = counts.stream().mapToInt(Integer::intValue).sum();
    if (totalRecords == 0) {
      assertThat(footer.positions()).isEmpty();
      assertThat(footer.latestRecordTimestamp()).isEmpty();
    } else {
      assertThat(footer.positions()).isEqualTo(Optional.of(new PositionRange(1, totalRecords)));
      assertThat(footer.latestRecordTimestamp()).isEqualTo(OptionalLong.of(1_000L + totalRecords));
    }
  }

  @Property(tries = 40)
  void shouldPreserveAllEntriesAcrossMultiSegmentRollup(
      @ForAll @Size(min = 2, max = 25) final List<@IntRange(min = 0, max = 3) Integer> counts,
      @ForAll @IntRange(min = 1, max = 10) final int splitAt,
      @ForAll @IntRange(min = 100, max = 2_000) final int maxFrameBytes)
      throws IOException {
    // given
    final var journal = TestJournals.journal(counts, 1, 1);
    final int cut = Math.max(1, splitAt % journal.size());
    final var seg1 =
        TestJournals.write(journal.subList(0, cut), BackupSegmentLevel.BROKER, maxFrameBytes);
    final var seg2 =
        TestJournals.write(
            journal.subList(cut, journal.size()), BackupSegmentLevel.BROKER, maxFrameBytes);

    // when
    final var combined = new ArrayList<BackupSegmentEntry>();
    combined.addAll(
        BackupSegment.readAll(new ByteArrayInputStream(seg1), BackupSegmentFooter.decode(seg1)));
    combined.addAll(
        BackupSegment.readAll(new ByteArrayInputStream(seg2), BackupSegmentFooter.decode(seg2)));
    final var rolledUp = TestJournals.write(combined, BackupSegmentLevel.ROLLUP, maxFrameBytes);
    final var readBack =
        BackupSegment.readAll(
            new ByteArrayInputStream(rolledUp), BackupSegmentFooter.decode(rolledUp));

    // then
    assertThat(readBack).isEqualTo(journal);
    assertThat(TestJournals.write(readBack, BackupSegmentLevel.ROLLUP, maxFrameBytes))
        .isEqualTo(rolledUp);
  }

  @Property(tries = 30)
  void shouldRejectEveryObjectTruncationPoint(
      @ForAll @Size(min = 1, max = 8) final List<@IntRange(min = 0, max = 2) Integer> counts,
      @ForAll @IntRange(min = 1, max = 2_000) final int maxFrameBytes)
      throws IOException {
    // given
    final var object =
        TestJournals.write(
            TestJournals.journal(counts, 1, 1), BackupSegmentLevel.BROKER, maxFrameBytes);

    // when / then
    for (int len = 0; len < object.length; len++) {
      final var truncated = Arrays.copyOf(object, len);
      assertThatThrownBy(
              () -> {
                final var segment = BackupSegment.open(truncated.length, range(truncated));
                segment.readAll(new ByteArrayInputStream(truncated));
              })
          .as("object truncation at %d / %d", len, object.length)
          .isInstanceOf(BackupSegmentException.Corrupt.class);
    }
  }

  @Property(tries = 30)
  void shouldRejectEveryCompressedBodyTruncationPoint(
      @ForAll @Size(min = 1, max = 8) final List<@IntRange(min = 0, max = 2) Integer> counts,
      @ForAll @IntRange(min = 1, max = 2_000) final int maxFrameBytes)
      throws IOException {
    // given
    final var object =
        TestJournals.write(
            TestJournals.journal(counts, 1, 1), BackupSegmentLevel.BROKER, maxFrameBytes);
    final var fullFooter = BackupSegmentFooter.decode(object);
    final int fullBodyLength = (int) fullFooter.bodyLength();

    // when / then
    for (int len = 0; len < fullBodyLength; len++) {
      final var truncatedBody = Arrays.copyOf(object, len);
      assertThatThrownBy(
              () -> BackupSegment.readAll(new ByteArrayInputStream(truncatedBody), fullFooter))
          .as("body truncation at %d / %d", len, fullBodyLength)
          .isInstanceOf(BackupSegmentException.Corrupt.class);
    }
  }

  /**
   * Flipping any bit in the compressed body must never silently return corrupted entries: it either
   * fails with {@link BackupSegmentException.Corrupt}, or (for RFC 8878 ignored header bits such as
   * {@code Unused_bit} or a still-sufficient {@code Window_Descriptor}) decodes to the exact
   * unmodified journal.
   */
  @Property(tries = 100)
  void shouldNeverSilentlyCorruptBodyOnBitFlip(
      @ForAll @Size(min = 1, max = 10) final List<@IntRange(min = 0, max = 2) Integer> counts,
      @ForAll @IntRange(min = 1, max = 2_000) final int maxFrameBytes,
      @ForAll @IntRange(min = 0, max = 10_000) final int positionSeed,
      @ForAll @IntRange(min = 0, max = 7) final int bit)
      throws IOException {
    // given
    final var journal = TestJournals.journal(counts, 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, maxFrameBytes);
    final var footer = BackupSegmentFooter.decode(object);
    final int bodyLength = (int) footer.bodyLength();
    final var damaged = object.clone();
    damaged[positionSeed % bodyLength] ^= (byte) (1 << bit);

    // when / then
    try {
      final var entries = BackupSegment.readAll(new ByteArrayInputStream(damaged), footer);
      assertThat(entries).isEqualTo(journal);
    } catch (final BackupSegmentException.Corrupt expected) {
      // clean corruption failure
    }
  }

  @Property(tries = 25)
  void shouldRejectEveryTrailerBitFlip(
      @ForAll @Size(min = 1, max = 8) final List<@IntRange(min = 0, max = 2) Integer> counts,
      @ForAll @IntRange(min = 1, max = 2_000) final int maxFrameBytes)
      throws IOException {
    // given
    final var object =
        TestJournals.write(
            TestJournals.journal(counts, 1, 1), BackupSegmentLevel.BROKER, maxFrameBytes);
    final int bodyLength = (int) BackupSegmentFooter.decode(object).bodyLength();

    // when / then
    for (int i = bodyLength; i < object.length; i++) {
      for (int bit = 0; bit < 8; bit++) {
        final var damaged = object.clone();
        damaged[i] ^= (byte) (1 << bit);
        assertThatThrownBy(() -> BackupSegment.open(damaged.length, range(damaged)))
            .as(
                "bit %d flip at trailer offset %d (bodyLength=%d, total=%d)",
                bit, i, bodyLength, object.length)
            .isInstanceOf(BackupSegmentException.class);
      }
    }
  }

  static RangeFetcher range(final byte[] object) {
    return (offset, length) -> Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
  }
}
