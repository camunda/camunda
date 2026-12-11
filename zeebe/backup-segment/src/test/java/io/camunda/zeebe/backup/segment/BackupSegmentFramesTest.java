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

import com.github.luben.zstd.ZstdOutputStreamNoFinalizer;
import io.camunda.zeebe.backup.segment.BackupSegmentMetadata.FrameIndexEntry;
import io.camunda.zeebe.log.format.MalformedLogEntryException;
import io.camunda.zeebe.log.format.RawLogRecordCursor;
import io.camunda.zeebe.log.records.LogRecord;
import io.camunda.zeebe.log.records.LogRecordReader;
import io.camunda.zeebe.log.records.LogRecordView;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class BackupSegmentFramesTest {

  @Test
  void shouldCutMultiFrameRollupSegment() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(1, 2, 0, 2, 1, 2, 0, 1, 2, 1), 10, 100);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1_000);

    // when
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final var all = segment.readAll(new ByteArrayInputStream(object));

    // then
    assertThat(all).isEqualTo(journal);
    assertThat(segment.footer().level()).isEqualTo(BackupSegmentLevel.ROLLUP);
    assertThat(segment.metadata().frameIndex().size()).isGreaterThan(2);
  }

  @Test
  void shouldFetchSingleFrameByIndexInOneRangeRequest() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(2, 2, 2, 2, 2, 2, 2, 2), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1_000);
    final var fetches = new AtomicInteger();
    final var fetchedRanges = new ArrayList<BackupSegment.ByteRange>();
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              fetchedRanges.add(new BackupSegment.ByteRange(offset, length));
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });
    final int frameCount = segment.metadata().frameIndex().size();
    assertThat(frameCount).isGreaterThan(2);
    final int targetFrame = frameCount / 2;
    fetches.set(0);
    fetchedRanges.clear();

    // when
    final var frameEntries = segment.openFrame(targetFrame).readAll();

    // then
    assertThat(fetches.get()).isEqualTo(1);
    assertThat(fetchedRanges).containsExactly(segment.frameRange(targetFrame));
    assertThat(frameEntries).isNotEmpty();
    assertThat(journal).containsAll(frameEntries);
  }

  @Test
  void shouldRejectFrameIndexCoveringTwoConcatenatedZstdFrames() throws IOException {
    // given - forge metadata claiming frame 0 spans both zstd frames in the body
    final var journal = TestJournals.journal(List.of(1, 1), 1, 1);
    final var validObject = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1);
    final var validSegment =
        BackupSegment.open(validObject.length, BackupSegmentPropertyTest.range(validObject));
    assertThat(validSegment.metadata().frameIndex()).hasSize(2);

    final long bodyLength = validSegment.footer().bodyLength();
    final var forgedMeta =
        MetadataCodec.encode(
            new BackupSegmentMetadata(
                TestJournals.LOG_ID,
                List.of(new FrameIndexEntry(OptionalLong.of(1), 0)),
                Map.of()));
    final var forgedFooter =
        FooterCodec.encode(
            new BackupSegmentFooter(
                TestJournals.HISTORY,
                validSegment.footer().indices(),
                validSegment.footer().positions(),
                validSegment.footer().latestRecordTimestamp(),
                bodyLength,
                (int) Crc32c.of(forgedMeta),
                BackupSegmentLevel.ROLLUP,
                BackupSegmentFooter.BODY_FORMAT_VERSION,
                BackupSegmentFooter.FORMAT_VERSION));
    final var forgedObject = new ByteArrayOutputStream();
    forgedObject.write(validObject, 0, (int) bodyLength);
    forgedObject.write(forgedMeta);
    forgedObject.write(forgedFooter);
    final var bytes = forgedObject.toByteArray();
    final var forgedSegment =
        BackupSegment.open(bytes.length, BackupSegmentPropertyTest.range(bytes));

    // when / then
    assertThatThrownBy(() -> forgedSegment.openFrame(0))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("first zstd frame");
  }

  @Test
  void shouldRejectTruncatedNextFrameHeaderInsideBodyLength() throws IOException {
    // given - append 2 truncated bytes of a bogus next zstd frame header inside bodyLength
    final var journal = TestJournals.journal(List.of(1), 1, 1);
    final var valid = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1_000);
    final int validBodyLen = (int) BackupSegmentFooter.decode(valid).bodyLength();
    final var withTruncatedTrailer = new ByteArrayOutputStream();
    withTruncatedTrailer.write(valid, 0, validBodyLen);
    withTruncatedTrailer.write(new byte[] {0x28, (byte) 0xB5});
    final var body = withTruncatedTrailer.toByteArray();

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegment.readAll(
                    new ByteArrayInputStream(body),
                    body.length,
                    BackupSegmentFooter.BODY_FORMAT_VERSION))
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @Test
  void shouldFetchOnlyFirstFrameUntilFurtherEntriesAreRequested() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(2, 2, 2, 2, 2, 2, 2, 2), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1_000);
    final var fetches = new AtomicInteger();
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });
    final var frames = segment.metadata().frameIndex();
    assertThat(frames.size()).isGreaterThan(3);
    final long middlePos = frames.get(frames.size() / 2).firstPosition().orElseThrow();
    fetches.set(0);

    // when
    final BackupSegmentEntry firstEntry;
    try (var cursor = segment.openEntriesFrom(middlePos)) {
      firstEntry = TestJournals.nextCopy(cursor);
    }

    // then
    assertThat(firstEntry).isNotNull();
    assertThat(fetches.get()).isEqualTo(1);
  }

  @Test
  void shouldFetchRemainingFramesFromMiddlePosition() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(2, 2, 2, 2, 2, 2, 2, 2), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1_000);
    final var fetches = new AtomicInteger();
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });
    final var frames = segment.metadata().frameIndex();
    final int middleFrame = frames.size() / 2;
    final long middlePos = frames.get(middleFrame).firstPosition().orElseThrow();
    fetches.set(0);

    // when
    final var remaining = segment.openEntriesFrom(middlePos).readAll();

    // then
    assertThat(fetches.get()).isEqualTo(frames.size() - middleFrame);
    assertThat(remaining).isNotEmpty();
    assertThat(journal).endsWith(remaining.toArray(BackupSegmentEntry[]::new));
  }

  @Test
  void shouldStartAtFrameBeginningRightAfterTargetPosition() throws IOException {
    // given - one single-record frame per entry, at positions 1, 2, 3, and 4
    final var journal = TestJournals.journal(List.of(1, 1, 1, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var fetches = new AtomicInteger();
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });
    assertThat(segment.metadata().frameIndex()).hasSize(4);
    fetches.set(0);

    // when - frame 1 starts at afterPosition + 1, so frame 0 holds nothing after position 1
    final var entries = segment.openEntriesFrom(1).readAll();

    // then
    assertThat(entries).isEqualTo(journal.subList(1, 4));
    assertThat(fetches.get()).isEqualTo(3);
  }

  @Test
  void shouldNotSkipFrameAfterTransientRangeFetchFailure() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(1, 1, 1, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1);
    final var failOnceOnFrame1 = new AtomicBoolean(false);
    final var tailFetchesDone = new AtomicBoolean(false);
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              if (tailFetchesDone.get() && failOnceOnFrame1.compareAndSet(true, false)) {
                throw new IOException("simulated transient range fetch failure");
              }
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });
    assertThat(segment.metadata().frameIndex()).hasSize(4);
    tailFetchesDone.set(true);

    try (var cursor = segment.openEntriesFrom(0)) {
      assertThat(TestJournals.nextCopy(cursor)).isEqualTo(journal.get(0));
      failOnceOnFrame1.set(true);

      // when
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IOException.class)
          .hasMessageContaining("simulated transient range fetch failure");

      // then - subsequent next() must not silently skip frame 1
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("failed previously");
    }
  }

  @Test
  void shouldPerformZeroBodyFetchesWhenSegmentEndsAtOrBeforeTargetPosition() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(1, 2), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var fetches = new AtomicInteger();
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });
    fetches.set(0);

    // when
    final var entries = segment.openEntriesFrom(3).readAll();

    // then
    assertThat(entries).isEmpty();
    assertThat(fetches.get()).isZero();
  }

  @Test
  void shouldIncludeAllFramesWhenSegmentHasNoApplicationRecords() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(0, 0, 0), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));

    // when
    final var entries = segment.openEntriesFrom(0).readAll();
    final LogRecordView firstRecord;
    try (var reader =
        LogRecordReader.open(
            TestJournals.LOG_ID.partitionId(),
            segment.openEntries(new ByteArrayInputStream(object)).records())) {
      firstRecord = reader.next();
    }

    // then
    assertThat(segment.footer().positions()).isEmpty();
    assertThat(segment.footer().latestRecordTimestamp()).isEmpty();
    assertThat(entries).isEqualTo(journal);
    assertThat(firstRecord).isNull();
  }

  @Test
  void shouldDecodeRecordsThroughLogRecordReaderFromEntryCursor() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(0, 2, 0, 3, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 300);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final var decoded = new ArrayList<LogRecord>();

    // when
    try (var reader =
        LogRecordReader.open(
            TestJournals.LOG_ID.partitionId(),
            segment.openEntries(new ByteArrayInputStream(object)).records())) {
      for (var view = reader.next(); view != null; view = reader.next()) {
        decoded.add(view.decode());
      }
    }

    // then
    assertThat(decoded).extracting(LogRecord::position).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
  }

  @Test
  void shouldSupportEarlyStopOnLogRecordReaderWithoutFetchingLaterFrames() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(0, 2, 0, 3, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 300);
    final var fetches = new AtomicInteger();
    final var segment =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });
    fetches.set(0);

    // when
    final long firstPosition;
    try (var reader =
        LogRecordReader.open(
            TestJournals.LOG_ID.partitionId(), segment.openEntriesFrom(0).records())) {
      final var first = reader.next();
      assertThat(first).isNotNull();
      firstPosition = first.position();
    }

    // then
    assertThat(firstPosition).isEqualTo(1L);
    assertThat(fetches.get()).isEqualTo(1);
  }

  @Test
  void shouldPropagateMalformedLogEntryUnwrappedAndFailSubsequentReads() throws IOException {
    // given
    final var corruptRaftEntry = BackupSegmentEntry.create(1, 1, new byte[] {0x01, 0x02, 0x03});
    final var validFollowingEntry = TestJournals.journal(List.of(1), 2, 2).getFirst();
    final var bodyOut = new ByteArrayOutputStream();
    try (var zstd = new ZstdOutputStreamNoFinalizer(bodyOut)) {
      zstd.setChecksum(true);
      EntryCodec.write(zstd, corruptRaftEntry);
      EntryCodec.write(zstd, validFollowingEntry);
    }
    final var body = bodyOut.toByteArray();

    try (var cursor =
        BackupSegment.openEntries(
                new ByteArrayInputStream(body),
                body.length,
                BackupSegmentFooter.BODY_FORMAT_VERSION)
            .records()) {
      // when
      assertThatThrownBy(cursor::next)
          .isInstanceOf(MalformedLogEntryException.class)
          .isNotInstanceOf(BackupSegmentException.class);

      // then - cursor transitions to terminal failed state so retries never skip
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("failed previously");
    }
  }

  @Test
  void shouldPropagateRangeFetcherIoExceptionUnwrappedOnOpen() throws IOException {
    // given
    final var object =
        TestJournals.write(
            TestJournals.journal(List.of(1), 1, 1), BackupSegmentLevel.BROKER, 1_000);

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegment.open(
                    object.length,
                    (o, l) -> {
                      throw new IOException("simulated S3 connection reset");
                    }))
        .isInstanceOf(IOException.class)
        .isNotInstanceOf(BackupSegmentException.class)
        .hasMessageContaining("simulated S3 connection reset");
  }

  @Test
  void shouldPropagateStreamIoExceptionUnwrappedOnOpenEntries() throws IOException {
    // given
    final var object =
        TestJournals.write(
            TestJournals.journal(List.of(1), 1, 1), BackupSegmentLevel.BROKER, 1_000);
    final var footer = BackupSegmentFooter.decode(object);
    final var failingStream =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("simulated stream timeout");
          }

          @Override
          public int read(final byte[] b, final int off, final int len) throws IOException {
            throw new IOException("simulated stream timeout");
          }
        };

    // when / then
    try (var cursor = BackupSegment.openEntries(failingStream, footer)) {
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IOException.class)
          .isNotInstanceOf(BackupSegmentException.class)
          .hasMessageContaining("simulated stream timeout");
    }
  }

  @Test
  void shouldStopAtExactBodyLengthEvenWhenAnotherZstdFrameFollowsImmediately() throws IOException {
    // given
    final var first = TestJournals.journal(List.of(1), 1, 1);
    final var second = TestJournals.journal(List.of(1), 2, 2);
    final var obj1 = TestJournals.write(first, BackupSegmentLevel.BROKER, 100);
    final var obj2 = TestJournals.write(second, BackupSegmentLevel.BROKER, 100);
    final int body1Len = (int) BackupSegmentFooter.decode(obj1).bodyLength();
    final int body2Len = (int) BackupSegmentFooter.decode(obj2).bodyLength();
    final var concatenated = new byte[body1Len + body2Len];
    System.arraycopy(obj1, 0, concatenated, 0, body1Len);
    System.arraycopy(obj2, 0, concatenated, body1Len, body2Len);

    // when
    final var read =
        BackupSegment.readAll(
            new ByteArrayInputStream(concatenated),
            body1Len,
            BackupSegmentFooter.BODY_FORMAT_VERSION);

    // then
    assertThat(read).isEqualTo(first);
  }

  @Test
  void shouldReturnNullAfterIdempotentCloseOnRecordCursor() throws IOException {
    // given
    final var closeCount = new AtomicInteger();
    final BackupSegmentEntryCursor spy =
        new BackupSegmentEntryCursor() {
          @Override
          public BackupSegmentEntry next() {
            return TestJournals.journal(List.of(1), 1, 1).getFirst();
          }

          @Override
          public void close() {
            closeCount.incrementAndGet();
          }
        };
    final var records = spy.records();
    assertThat(records.next()).isNotNull();

    // when
    records.close();
    records.close();
    final var afterClose = records.next();

    // then
    assertThat(afterClose).isNull();
    assertThat(closeCount.get()).isEqualTo(1);
  }

  @Test
  void shouldRejectEntrySplitAcrossTwoZstdFramesOnFullBodyPath() throws IOException {
    // given
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var rawEntry = new ByteArrayOutputStream();
    EntryCodec.write(rawEntry, entry);
    final var entryBytes = rawEntry.toByteArray();
    final int split = entryBytes.length / 2;

    final var bodyOut = new ByteArrayOutputStream();
    try (var frame1 = new ZstdOutputStreamNoFinalizer(bodyOut)) {
      frame1.setChecksum(true);
      frame1.write(entryBytes, 0, split);
    }
    try (var frame2 = new ZstdOutputStreamNoFinalizer(bodyOut)) {
      frame2.setChecksum(true);
      frame2.write(entryBytes, split, entryBytes.length - split);
    }
    final var body = bodyOut.toByteArray();

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegment.readAll(
                    new ByteArrayInputStream(body),
                    body.length,
                    BackupSegmentFooter.BODY_FORMAT_VERSION))
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @Test
  void shouldRejectZstdFrameWithoutContentChecksumOnFullBodyPath() throws IOException {
    // given
    final var body = frameWithoutChecksum();

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegment.readAll(
                    new ByteArrayInputStream(body),
                    body.length,
                    BackupSegmentFooter.BODY_FORMAT_VERSION))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("content checksum");
  }

  @Test
  void shouldRejectZstdFrameWithoutContentChecksumOnRangedPath() throws IOException {
    // given
    final var body = frameWithoutChecksum();
    final var objBytes =
        segmentObject(
            body,
            List.of(new FrameIndexEntry(OptionalLong.of(1), 0)),
            new IndexRange(1, 1),
            new PositionRange(1, 1));
    final var segment =
        BackupSegment.open(objBytes.length, BackupSegmentPropertyTest.range(objBytes));

    // when / then
    assertThatThrownBy(() -> segment.openFrame(0).readAll())
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("content checksum");
  }

  @Test
  void shouldRejectOversizedWindowFrameAfterValidFrame() throws IOException {
    // given - valid frame followed by a checksummed frame declaring a 9 MiB window
    final var journal = TestJournals.journal(List.of(1, 1), 1, 1);
    final var validFrame = zstdFrame(journal.get(0));
    final var oversizedWindowFrame = zstdFrame(journal.get(1));
    assertThat(oversizedWindowFrame[4] & 0x23).isZero();
    assertThat(oversizedWindowFrame[5]).isEqualTo((byte) 0x68);
    oversizedWindowFrame[5] = 0x69;
    final var body = new ByteArrayOutputStream();
    body.write(validFrame);
    body.write(oversizedWindowFrame);
    final var bodyBytes = body.toByteArray();
    final var object =
        segmentObject(
            bodyBytes,
            List.of(
                new FrameIndexEntry(OptionalLong.of(1), 0),
                new FrameIndexEntry(OptionalLong.of(2), validFrame.length)),
            new IndexRange(1, 2),
            new PositionRange(1, 2));
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));

    // when / then - full-body path keeps the 8 MiB window limit across frame resets
    try (var cursor = segment.openEntries(new ByteArrayInputStream(bodyBytes))) {
      assertThat(TestJournals.nextCopy(cursor)).isEqualTo(journal.get(0));
      assertThatThrownBy(cursor::next).isInstanceOf(BackupSegmentException.Corrupt.class);
    }

    // and ranged paths reject the same frame
    assertThat(segment.openFrame(0).readAll()).containsExactly(journal.get(0));
    assertThatThrownBy(() -> segment.openFrame(1).readAll())
        .isInstanceOf(BackupSegmentException.Corrupt.class);
    try (var cursor = segment.openEntriesFrom(0)) {
      assertThat(TestJournals.nextCopy(cursor)).isEqualTo(journal.get(0));
      assertThatThrownBy(cursor::next).isInstanceOf(BackupSegmentException.Corrupt.class);
    }
  }

  @Test
  void shouldReturnBodyRangeFromFirstEligibleFrame() throws IOException {
    // given - one single-record frame per entry, at positions 1, 2, 3, and 4
    final var journal = TestJournals.journal(List.of(1, 1, 1, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final long bodyLength = segment.footer().bodyLength();
    assertThat(segment.metadata().frameIndex()).hasSize(4);

    // when / then
    assertThat(segment.bodyRangeFrom(-1)).contains(new BackupSegment.ByteRange(0, bodyLength));
    assertThat(segment.bodyRangeFrom(0)).contains(new BackupSegment.ByteRange(0, bodyLength));
    for (int frame = 1; frame < 4; frame++) {
      final long start = segment.frameRange(frame).offset();
      assertThat(segment.bodyRangeFrom(frame))
          .as("after position %d", frame)
          .contains(new BackupSegment.ByteRange(start, bodyLength - start));
    }
    assertThat(segment.bodyRangeFrom(4)).isEmpty();
    assertThat(segment.bodyRangeFrom(Long.MAX_VALUE)).isEmpty();
  }

  @Test
  void shouldMatchOpenEntriesFromWhenSelectingBodyRangeAcrossNonApplicationFrames()
      throws IOException {
    // given - frames [initial], [position 1], [configuration], [position 2], [position 3]
    final var journal = TestJournals.journal(List.of(0, 1, 0, 1, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final long bodyLength = segment.footer().bodyLength();
    assertThat(segment.metadata().frameIndex()).hasSize(5);

    for (long afterPosition = -1; afterPosition <= 3; afterPosition++) {
      // when
      final var range = segment.bodyRangeFrom(afterPosition);
      final var expected = segment.openEntriesFrom(afterPosition).readAll();

      // then
      if (expected.isEmpty()) {
        assertThat(range).as("after position %d", afterPosition).isEmpty();
        continue;
      }
      assertThat(range).as("after position %d", afterPosition).isPresent();
      final var offset = (int) range.get().offset();
      final var length = range.get().length();
      assertThat(offset + length).isEqualTo(bodyLength);
      assertThat(
              segment
                  .openEntries(new ByteArrayInputStream(object, offset, (int) length), length)
                  .readAll())
          .as("after position %d", afterPosition)
          .isEqualTo(expected);
    }
    assertThat(segment.bodyRangeFrom(0).orElseThrow().offset())
        .isEqualTo(segment.frameRange(1).offset());
    assertThat(segment.bodyRangeFrom(1).orElseThrow().offset())
        .isEqualTo(segment.frameRange(3).offset());
  }

  @Test
  void shouldReturnWholeBodyRangeForSegmentWithoutRecords() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(0, 0), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));

    // when
    final var range = segment.bodyRangeFrom(Long.MAX_VALUE);

    // then
    assertThat(range).contains(new BackupSegment.ByteRange(0, segment.footer().bodyLength()));
  }

  @Test
  void shouldReuseSingleEntryViewAcrossNextCalls() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(1, 0, 2), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1 << 20);
    final var footer = BackupSegmentFooter.decode(object);

    try (var cursor = BackupSegment.openEntries(new ByteArrayInputStream(object), footer)) {
      // when
      final var first = cursor.next();
      final var firstCopy = first.copy();
      final var second = cursor.next();

      // then
      assertThat(second).isSameAs(first);
      assertThat(firstCopy).isEqualTo(journal.get(0));
      assertThat(second.copy()).isEqualTo(journal.get(1));
      assertThat(TestJournals.bytes(second.data()))
          .isEqualTo(TestJournals.bytes(journal.get(1).data()));
    }
  }

  @Test
  void shouldRollUpSegmentsByAppendingReusedCursorViews() throws IOException {
    // given
    final var first = TestJournals.journal(List.of(1, 0, 2), 1, 1);
    final var second = TestJournals.journal(List.of(2, 1), 4, 4);
    final var objects =
        List.of(
            TestJournals.write(first, BackupSegmentLevel.BROKER, 1),
            TestJournals.write(second, BackupSegmentLevel.BROKER, 1 << 20));
    final var rolledUp = new ByteArrayOutputStream();

    // when
    try (var writer =
        BackupSegmentWriter.open(
            rolledUp,
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT
                .withLevel(BackupSegmentLevel.ROLLUP)
                .withMaxFrameBytes(1_000))) {
      for (final var object : objects) {
        final var footer = BackupSegmentFooter.decode(object);
        try (var cursor = BackupSegment.openEntries(new ByteArrayInputStream(object), footer)) {
          for (BackupSegmentEntryView entry; (entry = cursor.next()) != null; ) {
            writer.append(entry);
          }
        }
      }
      writer.finish();
    }

    // then
    final var expected = new ArrayList<>(first);
    expected.addAll(second);
    assertThat(rolledUp.toByteArray())
        .isEqualTo(TestJournals.write(expected, BackupSegmentLevel.ROLLUP, 1_000));
  }

  @Test
  void shouldStreamEntriesLargerThanSlab() throws IOException {
    // given - one frame mixing small entries, an entry above the slab, and one above 4 MiB
    final var entries = mixedLargeEntries();
    final var body = compressEntries(entries);

    // when
    final var read =
        BackupSegment.readAll(
            new ByteArrayInputStream(body), body.length, BackupSegmentFooter.BODY_FORMAT_VERSION);

    // then
    assertThat(read).isEqualTo(entries);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldRejectTruncatedBodyContainingLargeEntries(final boolean truncateAtHalf)
      throws IOException {
    // given
    final var body = compressEntries(mixedLargeEntries());
    final int truncatedLength = truncateAtHalf ? body.length / 2 : body.length - 1;

    // when / then
    assertThatThrownBy(
            () ->
                BackupSegment.readAll(
                    new ByteArrayInputStream(body, 0, truncatedLength),
                    truncatedLength,
                    BackupSegmentFooter.BODY_FORMAT_VERSION))
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @Test
  void shouldStreamLargeIncompressibleFramesOverChunkLimitedInputStream() throws IOException {
    // given - multi-frame incompressible segment exceeding 64 KiB internal buffers
    final var entries = largeIncompressibleEntries();
    final var body = compressSeparateFrames(entries, new ArrayList<>());
    assertThat(body.length).isGreaterThan(256 * 1024);
    final var chunked =
        new InputStream() {
          private int pos;

          @Override
          public int read() {
            return pos < body.length ? body[pos++] & 0xFF : -1;
          }

          @Override
          public int read(final byte[] b, final int off, final int len) {
            if (pos >= body.length) {
              return -1;
            }
            final int n = Math.min(Math.min(len, 3), body.length - pos);
            System.arraycopy(body, pos, b, off, n);
            pos += n;
            return n;
          }
        };

    // when
    final var decoded =
        BackupSegment.readAll(chunked, body.length, BackupSegmentFooter.BODY_FORMAT_VERSION);

    // then
    assertThat(decoded).isEqualTo(entries);
  }

  @Test
  void shouldReadLargeIncompressibleFramesIndividuallyViaOpenFrame() throws IOException {
    // given
    final var entries = largeIncompressibleEntries();
    final var frameIndex = new ArrayList<FrameIndexEntry>();
    final var body = compressSeparateFrames(entries, frameIndex);
    final var metaBytes =
        MetadataCodec.encode(new BackupSegmentMetadata(TestJournals.LOG_ID, frameIndex, Map.of()));
    final var footerBytes =
        FooterCodec.encode(
            new BackupSegmentFooter(
                TestJournals.HISTORY,
                new IndexRange(1, entries.size()),
                Optional.empty(),
                OptionalLong.empty(),
                body.length,
                (int) Crc32c.of(metaBytes),
                BackupSegmentLevel.ROLLUP,
                BackupSegmentFooter.BODY_FORMAT_VERSION,
                BackupSegmentFooter.FORMAT_VERSION));
    final var fullObj = new ByteArrayOutputStream();
    fullObj.write(body);
    fullObj.write(metaBytes);
    fullObj.write(footerBytes);
    final var objBytes = fullObj.toByteArray();
    final var segment =
        BackupSegment.open(objBytes.length, BackupSegmentPropertyTest.range(objBytes));

    // when / then
    for (int i = 0; i < entries.size(); i++) {
      assertThat(segment.openFrame(i).readAll()).containsExactly(entries.get(i));
    }
  }

  @Test
  void shouldOpen512FrameRollupInSingleTailGuessFetch() throws IOException {
    // given - ~2 GiB raw L1 rollup at 4 MiB/frame fits inside TAIL_GUESS (16 KiB)
    final var realisticLogId =
        new LogId(
            "11111111-2222-3333-4444-555555555555", "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", 42);
    final var object = syntheticSegmentWithFrameCount(realisticLogId, 512);
    final var fetches = new AtomicInteger();

    // when
    final var opened =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });

    // then
    assertThat(fetches.get()).isEqualTo(1);
    assertThat(opened.metadata().frameIndex()).hasSize(512);
  }

  @Test
  void shouldFallBackToTwoFetchesWhenRollupExceedsTailGuess() throws IOException {
    // given - 1,100 frames (~4.4 GiB raw at 4 MiB/frame) exceeds 16 KiB TAIL_GUESS
    final var realisticLogId =
        new LogId(
            "11111111-2222-3333-4444-555555555555", "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", 42);
    final var object = syntheticSegmentWithFrameCount(realisticLogId, 1_100);
    final var fetches = new AtomicInteger();

    // when
    final var opened =
        BackupSegment.open(
            object.length,
            (offset, length) -> {
              fetches.incrementAndGet();
              return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
            });

    // then
    assertThat(fetches.get()).isEqualTo(2);
    assertThat(opened.metadata().frameIndex()).hasSize(1_100);
  }

  @Test
  void shouldReleaseOversizedBuffersAcrossConsecutiveRollupAndRecordCursorReads()
      throws IOException {
    // given - segment holding two consecutive >4 MiB application entries
    final int oversizedBytes = EntryCodec.DIRECT_READ_THRESHOLD + 64 * 1024;
    final var sourceObject =
        TestJournals.write(
            List.of(
                TestJournals.largeApplicationEntry(1, 10, oversizedBytes),
                TestJournals.largeApplicationEntry(2, 20, oversizedBytes)),
            BackupSegmentLevel.BROKER,
            BackupSegmentWriter.DEFAULT_MAX_FRAME_BYTES);
    final var sourceSegment =
        BackupSegment.open(sourceObject.length, BackupSegmentPropertyTest.range(sourceObject));

    // when - stream consecutive oversized entries straight from BackupSegment into a rollup writer
    final var rolledUp = new ByteArrayOutputStream();
    final BackupSegmentFooter rollupFooter;
    try (var cursor = sourceSegment.openEntries(new ByteArrayInputStream(sourceObject));
        var writer =
            BackupSegmentWriter.open(
                rolledUp,
                TestJournals.LOG_ID,
                TestJournals.HISTORY,
                BackupSegmentWriter.Options.DEFAULT.withLevel(BackupSegmentLevel.ROLLUP))) {
      final var firstArrayRef = readAndAppendFromCursor(cursor, writer);
      final var secondView = cursor.next();
      assertThat(secondView).isNotNull();
      assertCollected(firstArrayRef);
      writer.append(secondView);
      assertThat(cursor.next()).isNull();
      rollupFooter = writer.finish();
    }

    // then - rollup matches both entries
    assertThat(rollupFooter.indices()).isEqualTo(new IndexRange(1, 2));
    assertThat(rollupFooter.positions()).contains(new PositionRange(10, 20));

    // and - RawRecordCursorAdapter releases each oversized entry before advancing and at EOF
    final var arrayRefs = new ArrayList<WeakReference<byte[]>>();
    try (var rawEntries = sourceSegment.openEntries(new ByteArrayInputStream(sourceObject));
        var trackingEntries = trackingCursor(rawEntries, arrayRefs);
        var recordCursor = trackingEntries.records()) {
      assertThat(nextPosition(recordCursor)).isEqualTo(10L);
      assertThat(nextPosition(recordCursor)).isEqualTo(20L);
      assertCollected(arrayRefs.get(0));
      assertThat(recordCursor.next()).isNull();
      assertCollected(arrayRefs.get(1));
    }
  }

  private static BackupSegmentEntryCursor trackingCursor(
      final BackupSegmentEntryCursor delegate, final List<WeakReference<byte[]>> seenArrays) {
    return new BackupSegmentEntryCursor() {
      @Override
      public BackupSegmentEntryView next() throws IOException {
        final var view = delegate.next();
        if (view != null) {
          seenArrays.add(new WeakReference<>(view.serializedRecord().byteArray()));
        }
        return view;
      }

      @Override
      public void close() throws IOException {
        delegate.close();
      }
    };
  }

  private static long nextPosition(final RawLogRecordCursor<IOException> cursor)
      throws IOException {
    final var record = cursor.next();
    assertThat(record).isNotNull();
    return record.position();
  }

  private static WeakReference<byte[]> readAndAppendFromCursor(
      final BackupSegmentEntryCursor cursor, final BackupSegmentWriter writer) throws IOException {
    final var view = cursor.next();
    assertThat(view).isNotNull();
    final var ref = new WeakReference<>(view.serializedRecord().byteArray());
    writer.append(view);
    return ref;
  }

  private static void assertCollected(final WeakReference<byte[]> ref) {
    for (int i = 0; i < 25 && ref.get() != null; i++) {
      System.gc();
      if (ref.get() != null) {
        Thread.yield();
      }
    }
    assertThat(ref.get()).as("oversized entry array should be collectable").isNull();
  }

  private static byte[] frameWithoutChecksum() throws IOException {
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var bodyOut = new ByteArrayOutputStream();
    try (var noChecksumFrame = new ZstdOutputStreamNoFinalizer(bodyOut)) {
      noChecksumFrame.setChecksum(false);
      EntryCodec.write(noChecksumFrame, entry);
    }
    return bodyOut.toByteArray();
  }

  private static List<BackupSegmentEntry> mixedLargeEntries() {
    final var rng = new Random(0x5E6_0002L);
    final var entries = new ArrayList<BackupSegmentEntry>();
    for (final int length : new int[] {10, 300 * 1024, 20, 5 * 1024 * 1024 + 3, 30}) {
      final var payload = new byte[length];
      rng.nextBytes(payload);
      entries.add(BackupSegmentEntry.create(entries.size() + 1L, -1L, payload));
    }
    return entries;
  }

  private static byte[] compressEntries(final List<BackupSegmentEntry> entries) throws IOException {
    final var bodyOut = new ByteArrayOutputStream();
    try (var zstd = new ZstdOutputStreamNoFinalizer(bodyOut)) {
      zstd.setChecksum(true);
      zstd.setWindowLog(ActiveFrame.WINDOW_LOG);
      for (final var entry : entries) {
        EntryCodec.write(zstd, entry);
      }
    }
    return bodyOut.toByteArray();
  }

  private static List<BackupSegmentEntry> largeIncompressibleEntries() {
    final var rng = new Random(0x5E6_0001L);
    final var entries = new ArrayList<BackupSegmentEntry>();
    for (int i = 0; i < 3; i++) {
      final var randomPayload = new byte[96 * 1024];
      rng.nextBytes(randomPayload);
      entries.add(BackupSegmentEntry.create(i + 1L, -1L, randomPayload));
    }
    return entries;
  }

  private static byte[] compressSeparateFrames(
      final List<BackupSegmentEntry> entries, final List<FrameIndexEntry> frameIndex)
      throws IOException {
    final var bodyOut = new ByteArrayOutputStream();
    for (final var entry : entries) {
      frameIndex.add(new FrameIndexEntry(OptionalLong.empty(), bodyOut.size()));
      try (var zstd = new ZstdOutputStreamNoFinalizer(bodyOut)) {
        zstd.setChecksum(true);
        zstd.setWindowLog(ActiveFrame.WINDOW_LOG);
        EntryCodec.write(zstd, entry);
      }
    }
    return bodyOut.toByteArray();
  }

  private static byte[] zstdFrame(final BackupSegmentEntry entry) throws IOException {
    final var out = new ByteArrayOutputStream();
    try (var zstd = new ZstdOutputStreamNoFinalizer(out)) {
      zstd.setChecksum(true);
      zstd.setWindowLog(23);
      EntryCodec.write(zstd, entry);
    }
    return out.toByteArray();
  }

  private static byte[] segmentObject(
      final byte[] body,
      final List<FrameIndexEntry> frames,
      final IndexRange indices,
      final PositionRange positions)
      throws IOException {
    final var metadata =
        MetadataCodec.encode(new BackupSegmentMetadata(TestJournals.LOG_ID, frames, Map.of()));
    final var footer =
        FooterCodec.encode(
            new BackupSegmentFooter(
                TestJournals.HISTORY,
                indices,
                Optional.of(positions),
                OptionalLong.of(1_001L),
                body.length,
                (int) Crc32c.of(metadata),
                BackupSegmentLevel.BROKER,
                BackupSegmentFooter.BODY_FORMAT_VERSION,
                BackupSegmentFooter.FORMAT_VERSION));
    final var object = new ByteArrayOutputStream();
    object.write(body);
    object.write(metadata);
    object.write(footer);
    return object.toByteArray();
  }

  private static byte[] syntheticSegmentWithFrameCount(final LogId logId, final int frameCount) {
    final var frameIndex = new ArrayList<FrameIndexEntry>(frameCount);
    for (int i = 0; i < frameCount; i++) {
      frameIndex.add(new FrameIndexEntry(OptionalLong.of(i * 100L + 1), i * 16L));
    }
    final long bodyLength = frameCount * 16L;
    final var metaBytes =
        MetadataCodec.encode(new BackupSegmentMetadata(logId, frameIndex, Map.of()));
    final var footerBytes =
        FooterCodec.encode(
            new BackupSegmentFooter(
                TestJournals.HISTORY,
                new IndexRange(1, frameCount),
                Optional.of(new PositionRange(1, frameCount * 100L)),
                OptionalLong.of(1_000L),
                bodyLength,
                (int) Crc32c.of(metaBytes),
                BackupSegmentLevel.ROLLUP,
                BackupSegmentFooter.BODY_FORMAT_VERSION,
                BackupSegmentFooter.FORMAT_VERSION));
    final var object = new byte[(int) bodyLength + metaBytes.length + footerBytes.length];
    System.arraycopy(metaBytes, 0, object, (int) bodyLength, metaBytes.length);
    System.arraycopy(
        footerBytes, 0, object, (int) bodyLength + metaBytes.length, footerBytes.length);
    return object;
  }
}
