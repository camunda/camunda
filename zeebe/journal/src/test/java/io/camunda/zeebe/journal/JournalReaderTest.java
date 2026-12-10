/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal;

import static io.camunda.zeebe.journal.file.SegmentedJournal.ASQN_IGNORE;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.journal.file.SegmentedJournal;
import io.camunda.zeebe.journal.util.MockJournalMetastore;
import io.camunda.zeebe.util.buffer.BufferWriter;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.agrona.CloseHelper;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class JournalReaderTest {

  private static final int ENTRIES = 4;

  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final UnsafeBuffer data = new UnsafeBuffer("test".getBytes(StandardCharsets.UTF_8));
  private final BufferWriter recordDataWriter = new DirectBufferWriter(data);
  private JournalReader reader;
  private SegmentedJournal journal;

  @BeforeEach
  public void setup(final @TempDir Path tempDir) {
    journal =
        SegmentedJournal.builder(meterRegistry)
            .withDirectory(tempDir.resolve("data"))
            .withJournalIndexDensity(5)
            .withMetaStore(new MockJournalMetastore())
            .build();
    reader = journal.openReader();
  }

  @AfterEach
  public void teardown() {
    CloseHelper.quietClose(journal);
  }

  @Test
  void shouldSeek() {
    // given
    for (int i = 1; i <= ENTRIES; i++) {
      journal.append(i, recordDataWriter).index();
    }

    // when
    final long nextIndex = reader.seek(2);

    // then
    for (int i = 0; i < 3; i++) {
      final JournalRecord record = reader.next();
      assertThat(record.asqn()).isEqualTo(nextIndex + i);
      assertThat(record.index()).isEqualTo(nextIndex + i);
      assertThat(record.data()).isEqualTo(data);
    }
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldSeekToFirst() {
    // given
    for (int i = 1; i <= ENTRIES; i++) {
      journal.append(i, recordDataWriter).index();
    }
    reader.next(); // move reader before seekToFirst
    reader.next();

    // when
    final long nextIndex = reader.seekToFirst();

    // then
    assertThat(nextIndex).isEqualTo(journal.getFirstIndex());
    final JournalRecord record = reader.next();
    assertThat(record.index()).isEqualTo(nextIndex);
    assertThat(record.asqn()).isEqualTo(1);
  }

  @Test
  void shouldSeekToLast() {
    // given
    for (int i = 1; i <= ENTRIES; i++) {
      journal.append(i, recordDataWriter).index();
    }

    // when
    final long nextIndex = reader.seekToLast();

    // then
    assertThat(nextIndex).isEqualTo(journal.getLastIndex());
    final JournalRecord record = reader.next();
    assertThat(record.index()).isEqualTo(nextIndex);
    assertThat(record.asqn()).isEqualTo(4);
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldNotReadIfSeekIsHigherThanLast() {
    // given
    for (int i = 1; i <= ENTRIES; i++) {
      journal.append(i, recordDataWriter).index();
    }

    // when
    final long nextIndex = reader.seek(99L);

    // then
    assertThat(nextIndex).isEqualTo(journal.getLastIndex() + 1);
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldReadAppendedDataAfterSeek() {
    // given
    for (int i = 0; i < ENTRIES; i++) {
      journal.append(recordDataWriter).index();
    }

    // when
    final long nextIndex = reader.seek(99L);
    assertThat(reader.hasNext()).isFalse();
    journal.append(recordDataWriter);

    // then
    assertThat(nextIndex).isEqualTo(journal.getLastIndex());
    assertThat(reader.hasNext()).isTrue();
  }

  @Test
  void shouldSeekToAsqn() {
    // given that all records with index i will have an asqn of startAsqn + i
    final long startAsqn = 10;
    for (int i = 0; i < ENTRIES; i++) {
      assertThat(journal.append(startAsqn + i, recordDataWriter)).isNotNull();
    }
    assertThat(reader.hasNext()).isTrue();

    // when
    final long nextIndex = reader.seekToAsqn(startAsqn + 2);

    // then
    assertThat(nextIndex).isEqualTo(3);
    assertThat(reader.hasNext()).isTrue();

    final JournalRecord next = reader.next();
    assertThat(next.index()).isEqualTo(nextIndex);
    assertThat(next.asqn()).isEqualTo(startAsqn + 2);
  }

  @Test
  void shouldSeekToHighestAsqnLowerThanProvidedAsqn() {
    // given
    final var expectedRecord = journal.append(1, recordDataWriter);
    journal.append(5, recordDataWriter);

    // when
    final long nextIndex = reader.seekToAsqn(4);

    // then
    assertThat(nextIndex).isEqualTo(expectedRecord.index());
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next()).isEqualTo(expectedRecord);
  }

  @Test
  void shouldSeekToHighestAsqnWithinBoundIndex() {
    // given
    final var firstIndex = journal.append(1, recordDataWriter).index();
    final var secondIndex = journal.append(4, recordDataWriter).index();
    final var thirdIndex = journal.append(recordDataWriter).index();
    final var fourthIndex = journal.append(5, recordDataWriter).index();
    journal.append(recordDataWriter).index();

    // when - then
    assertThat(reader.seekToAsqn(5, firstIndex)).isEqualTo(firstIndex);
    assertThat(reader.next().asqn()).isEqualTo(1);

    assertThat(reader.seekToAsqn(5, secondIndex)).isEqualTo(secondIndex);
    assertThat(reader.next().asqn()).isEqualTo(4);

    assertThat(reader.seekToAsqn(5, thirdIndex)).isEqualTo(secondIndex);
    assertThat(reader.next().asqn()).isEqualTo(4);

    assertThat(reader.seekToAsqn(5, fourthIndex)).isEqualTo(fourthIndex);
    assertThat(reader.next().asqn()).isEqualTo(5);

    assertThat(reader.seekToAsqn(Long.MAX_VALUE)).isEqualTo(fourthIndex);
    assertThat(reader.next().asqn()).isEqualTo(5);
  }

  @Test
  void shouldSeekToLastAsqn() {
    // given
    final var expectedRecord = journal.append(5, recordDataWriter);
    journal.append(recordDataWriter);

    // when - then
    assertThat(reader.seekToAsqn(Long.MAX_VALUE)).isEqualTo(expectedRecord.index());
    assertThat(reader.next()).isEqualTo(expectedRecord);
  }

  @Test
  void shouldSeekToHighestLowerAsqnSkippingRecordsWithNoAsqn() {
    // given
    final var expectedRecord = journal.append(1, recordDataWriter);
    journal.append(recordDataWriter);
    journal.append(5, recordDataWriter);

    // when
    final long nextIndex = reader.seekToAsqn(3);

    // then
    assertThat(nextIndex).isEqualTo(expectedRecord.index());
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next()).isEqualTo(expectedRecord);
  }

  @Test
  void shouldSeekToFirstWhenAllAsqnIsHigher() {
    // given
    final var expectedRecord = journal.append(recordDataWriter);
    journal.append(5, recordDataWriter);

    // when
    final long nextIndex = reader.seekToAsqn(1);

    // then
    assertThat(nextIndex).isEqualTo(expectedRecord.index());
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next()).isEqualTo(expectedRecord);
    assertThat(reader.next().asqn()).isEqualTo(5);
  }

  @Test
  void shouldSeekToFirstIfLowerThanFirst() {
    // given
    for (int i = 1; i <= ENTRIES; i++) {
      journal.append(i, recordDataWriter).index();
    }

    // when
    final long nextIndex = reader.seek(-1);

    // then
    assertThat(nextIndex).isEqualTo(journal.getFirstIndex());
    assertThat(reader.hasNext()).isTrue();
    final JournalRecord record = reader.next();
    assertThat(record.asqn()).isEqualTo(1);
    assertThat(record.index()).isEqualTo(nextIndex);
    assertThat(record.data()).isEqualTo(data);
  }

  @Test
  void shouldSeekAfterTruncate() {
    // given
    long lastIndex = -1;
    for (int i = 1; i <= ENTRIES; i++) {
      lastIndex = journal.append(i, recordDataWriter).index();
    }

    // when
    journal.deleteAfter(lastIndex - 2);
    final long nextIndex = reader.seek(lastIndex - 2);

    // then
    assertThat(nextIndex).isEqualTo(lastIndex - 2);
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next().index()).isEqualTo(nextIndex);
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldSeekAfterCompact() {
    // given
    journal.append(1, recordDataWriter).index();
    journal.append(2, recordDataWriter).index();
    journal.append(3, recordDataWriter).index();

    // when
    journal.deleteUntil(3);
    final long nextIndex = reader.seek(3);

    // then
    assertThat(nextIndex).isEqualTo(3);
    final JournalRecord next = reader.next();
    assertThat(next.index()).isEqualTo(nextIndex);
    assertThat(next.asqn()).isEqualTo(3);
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldSeekToIndex() {
    // given
    long asqn = 1;
    JournalRecord lastRecordWritten = null;
    for (int i = 1; i <= ENTRIES; i++) {
      final JournalRecord record = journal.append(asqn++, recordDataWriter);
      assertThat(record.index()).isEqualTo(i);
      lastRecordWritten = record;
    }
    assertThat(reader.hasNext()).isTrue();

    // when - compact up to the first index of segment 3
    final long nextIndex = reader.seek(lastRecordWritten.index() - 1);

    // then
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next().index()).isEqualTo(nextIndex);
  }

  @Test
  void shouldSeekToFirstWithEmptyJournal() {
    // when
    final long nextIndex = reader.seekToFirst();

    // then
    assertThat(nextIndex).isEqualTo(journal.getFirstIndex());
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldSeekToLastWithEmptyJournal() {
    // when
    final long nextIndex = reader.seekToLast();

    // then
    assertThat(nextIndex).isEqualTo(journal.getLastIndex());
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldSeekToFirstWhenNoRecordsWithValidAsqnExists() {
    // given
    for (int i = 0; i < ENTRIES; i++) {
      journal.append(recordDataWriter);
    }

    // when
    final long nextIndex = reader.seekToAsqn(32);

    // then
    assertThat(nextIndex).isEqualTo(journal.getFirstIndex());
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next().asqn()).isEqualTo(ASQN_IGNORE);
  }

  @Test
  void shouldBoundInheritedBytesUntilIndexAndKeepReaderPosition() {
    // given - records 3 and 4 lie past the end index, e.g. not yet committed
    for (int i = 1; i <= ENTRIES; i++) {
      journal.append(i, recordDataWriter);
    }
    final var forwarding = new ForwardingJournalReader(reader);
    forwarding.seek(1);
    final long recordSize = forwarding.next().size();

    // when
    final long bytes = forwarding.bytesUntilIndex(2);

    // then
    assertThat(bytes).isEqualTo(recordSize);
    assertThat(forwarding.getNextIndex()).isEqualTo(2);
    assertThat(forwarding.next().index()).isEqualTo(2);
  }

  @Test
  void shouldCountInheritedBytesUntilUnboundedIndexThroughEnd() {
    // given
    for (int i = 1; i <= ENTRIES; i++) {
      journal.append(i, recordDataWriter);
    }
    final var forwarding = new ForwardingJournalReader(reader);
    forwarding.seek(2);

    // when
    final long bytes = forwarding.bytesUntilIndex(Long.MAX_VALUE);

    // then
    assertThat(bytes).isEqualTo(reader.bytesUntilEnd());
  }

  @Test
  void shouldMeasureInheritedBytesUntilIndexFromWhereReaderContinuesAfterTruncation() {
    // given - the reader read record 2 before a truncation replaced it
    journal.append(1, recordDataWriter);
    journal.append(2, recordDataWriter);
    final var forwarding = new ForwardingJournalReader(reader);
    forwarding.seek(2);
    forwarding.next();
    journal.deleteAfter(1);
    final var replacement = journal.append(20, recordDataWriter);

    // when
    final long bytes = forwarding.bytesUntilIndex(2);

    // then
    assertThat(bytes).isEqualTo(replacement.size());
    assertThat(forwarding.next().asqn()).isEqualTo(20);
  }

  @Test
  void shouldMeasureInheritedBytesUntilUnboundedIndexFromWhereReaderContinuesAfterTruncation() {
    // given - the reader read record 2 before a truncation replaced it
    journal.append(1, recordDataWriter);
    journal.append(2, recordDataWriter);
    final var forwarding = new ForwardingJournalReader(reader);
    forwarding.seek(2);
    forwarding.next();
    journal.deleteAfter(1);
    final var replacement = journal.append(20, recordDataWriter);

    // when
    final long bytes = forwarding.bytesUntilIndex(Long.MAX_VALUE);

    // then
    assertThat(bytes).isEqualTo(replacement.size());
    assertThat(forwarding.next().asqn()).isEqualTo(20);
  }

  /** Forwards every abstract method, so it inherits the default {@code bytesUntilIndex}. */
  private record ForwardingJournalReader(JournalReader delegate) implements JournalReader {

    @Override
    public long seek(final long index) {
      return delegate.seek(index);
    }

    @Override
    public long seekToFirst() {
      return delegate.seekToFirst();
    }

    @Override
    public long seekToLast() {
      return delegate.seekToLast();
    }

    @Override
    public long seekToAsqn(final long asqn) {
      return delegate.seekToAsqn(asqn);
    }

    @Override
    public long seekToAsqn(final long asqn, final long indexUpperBound) {
      return delegate.seekToAsqn(asqn, indexUpperBound);
    }

    @Override
    public long getNextIndex() {
      return delegate.getNextIndex();
    }

    @Override
    public long bytesUntilEnd() {
      return delegate.bytesUntilEnd();
    }

    @Override
    public boolean hasNext() {
      return delegate.hasNext();
    }

    @Override
    public JournalRecord next() {
      return delegate.next();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }
}
