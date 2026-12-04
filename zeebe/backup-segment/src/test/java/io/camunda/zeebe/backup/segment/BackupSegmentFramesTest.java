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
import io.camunda.zeebe.log.records.LogRecord;
import io.camunda.zeebe.log.records.LogRecordReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

final class BackupSegmentFramesTest {

  @Test
  void shouldCutMultiFrameRollupAndReadBackEveryEntry() throws IOException {
    final var journal = TestJournals.journal(List.of(1, 2, 0, 2, 1, 2, 0, 1, 2, 1), 10, 100);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1_000);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final var all =
        BackupSegment.readAll(new ByteArrayInputStream(object), segment.footer().bodyLength());

    assertThat(all).isEqualTo(journal);
    assertThat(segment.footer().level()).isEqualTo(BackupSegmentLevel.ROLLUP);
    assertThat(segment.metadata().frameIndex().size()).isGreaterThan(2);
  }

  @Test
  void shouldFetchAndStreamSingleFrameByIndex() throws IOException {
    final var journal = TestJournals.journal(List.of(2, 2, 2, 2, 2, 2, 2, 2), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1_000);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final int frameCount = segment.metadata().frameIndex().size();
    assertThat(frameCount).isGreaterThan(2);

    final var fetches = new AtomicInteger();
    final var fetchedRanges = new ArrayList<BackupSegment.ByteRange>();
    final RangeFetcher counting =
        (offset, length) -> {
          fetches.incrementAndGet();
          fetchedRanges.add(new BackupSegment.ByteRange(offset, length));
          return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
        };
    final var countingSegment = BackupSegment.open(object.length, counting);
    fetches.set(0);
    fetchedRanges.clear();

    final int targetFrame = frameCount / 2;
    final var frameEntries = countingSegment.openFrame(targetFrame).readAll();

    assertThat(fetches.get()).isEqualTo(1);
    assertThat(fetchedRanges).containsExactly(countingSegment.frameRange(targetFrame));
    assertThat(frameEntries).isNotEmpty();
    assertThat(journal).containsAll(frameEntries);
  }

  @Test
  void shouldRejectFrameIndexCoveringTwoConcatenatedZstdFrames() throws IOException {
    final var journal = TestJournals.journal(List.of(1, 1), 1, 1);
    final var validObject = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1);
    final var validSegment =
        BackupSegment.open(validObject.length, BackupSegmentPropertyTest.range(validObject));
    assertThat(validSegment.metadata().frameIndex()).hasSize(2);

    // Forge a metadata block claiming frame 0 covers both zstd frames in the body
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
                BackupSegmentFooter.FORMAT_VERSION));

    final var forgedObject = new ByteArrayOutputStream();
    forgedObject.write(validObject, 0, (int) bodyLength);
    forgedObject.write(forgedMeta);
    forgedObject.write(forgedFooter);
    final var bytes = forgedObject.toByteArray();

    final var forgedSegment =
        BackupSegment.open(bytes.length, BackupSegmentPropertyTest.range(bytes));
    assertThatThrownBy(() -> forgedSegment.openFrame(0))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("first zstd frame");
  }

  @Test
  void shouldRejectTruncatedNextFrameHeaderInsideBodyLength() throws IOException {
    final var journal = TestJournals.journal(List.of(1), 1, 1);
    final var valid = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1_000);
    final int validBodyLen = (int) BackupSegmentFooter.decode(valid).bodyLength();

    // Append 2 truncated bytes of a bogus next zstd frame header INSIDE bodyLength
    final var withTruncatedTrailer = new ByteArrayOutputStream();
    withTruncatedTrailer.write(valid, 0, validBodyLen);
    withTruncatedTrailer.write(new byte[] {0x28, (byte) 0xB5});
    final var body = withTruncatedTrailer.toByteArray();

    assertThatThrownBy(() -> BackupSegment.readAll(new ByteArrayInputStream(body), body.length))
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @Test
  void shouldFetchFramesLazilyOnOpenEntriesFrom() throws IOException {
    final var journal = TestJournals.journal(List.of(2, 2, 2, 2, 2, 2, 2, 2), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1_000);

    final var fetches = new AtomicInteger();
    final RangeFetcher counting =
        (offset, length) -> {
          fetches.incrementAndGet();
          return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
        };

    final var segment = BackupSegment.open(object.length, counting);
    final var frames = segment.metadata().frameIndex();
    assertThat(frames.size()).isGreaterThan(3);

    final int middleFrame = frames.size() / 2;
    final long middlePos = frames.get(middleFrame).firstPosition().orElseThrow();

    fetches.set(0);
    final BackupSegmentEntry firstEntry;
    try (var cursor = segment.openEntriesFrom(middlePos)) {
      firstEntry = TestJournals.nextCopy(cursor);
    }
    assertThat(firstEntry).isNotNull();
    assertThat(fetches.get()).isEqualTo(1);

    fetches.set(0);
    final var remaining = segment.openEntriesFrom(middlePos).readAll();
    assertThat(fetches.get()).isEqualTo(frames.size() - middleFrame);
    assertThat(remaining).isNotEmpty();
    assertThat(journal).endsWith(remaining.toArray(BackupSegmentEntry[]::new));
  }

  @Test
  void shouldStartAtTheFrameBeginningRightAfterThePositionOnOpenEntriesFrom() throws IOException {
    // given: one single-record frame per entry, at positions 1, 2, 3, and 4
    final var journal = TestJournals.journal(List.of(1, 1, 1, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var fetches = new AtomicInteger();
    final RangeFetcher counting =
        (offset, length) -> {
          fetches.incrementAndGet();
          return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
        };
    final var segment = BackupSegment.open(object.length, counting);
    assertThat(segment.metadata().frameIndex()).hasSize(4);
    fetches.set(0);

    // when: frame 1 starts at afterPosition + 1, so frame 0 holds nothing after afterPosition
    final var entries = segment.openEntriesFrom(1).readAll();

    // then
    assertThat(entries).isEqualTo(journal.subList(1, 4));
    assertThat(fetches.get()).isEqualTo(3);
  }

  @Test
  void shouldNotSkipFrameAfterTransientRangeFetchFailure() throws IOException {
    final var journal = TestJournals.journal(List.of(1, 1, 1, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 1);

    final var failOnceOnFrame1 = new AtomicBoolean(false);
    final var tailFetchesDone = new AtomicBoolean(false);
    final RangeFetcher flakyFetcher =
        (offset, length) -> {
          if (tailFetchesDone.get() && failOnceOnFrame1.compareAndSet(true, false)) {
            throw new IOException("simulated transient range fetch failure");
          }
          return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
        };

    final var segment = BackupSegment.open(object.length, flakyFetcher);
    assertThat(segment.metadata().frameIndex()).hasSize(4);
    tailFetchesDone.set(true);

    try (var cursor = segment.openEntriesFrom(0)) {
      // Frame 0 succeeds
      assertThat(TestJournals.nextCopy(cursor)).isEqualTo(journal.get(0));

      // Arm one-shot failure before frame 1 is fetched
      failOnceOnFrame1.set(true);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IOException.class)
          .hasMessageContaining("simulated transient range fetch failure");

      // Subsequent next() must NOT silently skip frame 1 to return frame 2 or EOF
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("failed previously");
    }
  }

  @Test
  void shouldReturnZeroBodyFetchesWhenSegmentIsAtOrBeforeAfterPosition() throws IOException {
    final var journal = TestJournals.journal(List.of(1, 2), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var fetches = new AtomicInteger();
    final RangeFetcher counting =
        (offset, length) -> {
          fetches.incrementAndGet();
          return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
        };

    final var segment = BackupSegment.open(object.length, counting);
    fetches.set(0);

    final var entries = segment.openEntriesFrom(3).readAll();
    assertThat(entries).isEmpty();
    assertThat(fetches.get()).isZero();
  }

  @Test
  void shouldIncludeAllFramesWhenSegmentHasNoApplicationRecords() throws IOException {
    final var journal = TestJournals.journal(List.of(0, 0, 0), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));

    assertThat(segment.footer().positions()).isEmpty();
    assertThat(segment.footer().latestRecordTimestamp()).isEmpty();
    assertThat(segment.openEntriesFrom(0).readAll()).isEqualTo(journal);

    try (var reader =
        LogRecordReader.open(
            TestJournals.LOG_ID.partitionId(),
            BackupSegment.openEntries(
                    new ByteArrayInputStream(object), segment.footer().bodyLength())
                .records())) {
      assertThat(reader.next()).isNull();
    }
  }

  @Test
  void shouldPlugCursorRecordsDirectlyIntoLogRecordReaderAndSupportEarlyStop() throws IOException {
    final var journal = TestJournals.journal(List.of(0, 2, 0, 3, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.ROLLUP, 300);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));

    final var decoded = new ArrayList<LogRecord>();
    try (var reader =
        LogRecordReader.open(
            TestJournals.LOG_ID.partitionId(),
            BackupSegment.openEntries(
                    new ByteArrayInputStream(object), segment.footer().bodyLength())
                .records())) {
      for (var view = reader.next(); view != null; view = reader.next()) {
        decoded.add(view.decode());
      }
    }
    assertThat(decoded).extracting(LogRecord::position).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);

    final var fetches = new AtomicInteger();
    final RangeFetcher counting =
        (offset, length) -> {
          fetches.incrementAndGet();
          return Arrays.copyOfRange(object, (int) offset, (int) (offset + length));
        };
    final var countingSegment = BackupSegment.open(object.length, counting);
    fetches.set(0);

    try (var reader =
        LogRecordReader.open(
            TestJournals.LOG_ID.partitionId(), countingSegment.openEntriesFrom(0).records())) {
      final var first = reader.next();
      assertThat(first).isNotNull();
      assertThat(first.position()).isEqualTo(1L);
    }
    assertThat(fetches.get()).isEqualTo(1);
  }

  @Test
  void shouldPropagateMalformedLogEntryExceptionAndTransportIoExceptionUnwrapped()
      throws IOException {
    // 1. Malformed RaftEntry followed by a valid entry: propagates MalformedLogEntryException
    // unwrapped AND transitions the record cursor to a terminal failed state so retries never skip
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
        BackupSegment.openEntries(new ByteArrayInputStream(body), body.length).records()) {
      assertThatThrownBy(cursor::next)
          .isInstanceOf(MalformedLogEntryException.class)
          .isNotInstanceOf(BackupSegmentException.class);
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("failed previously");
    }

    // 2. Transport IOException propagates unwrapped on both open and openEntries
    final var journal = TestJournals.journal(List.of(1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1_000);
    final var footer = BackupSegmentFooter.decode(object);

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
    try (var cursor = BackupSegment.openEntries(failingStream, footer.bodyLength())) {
      assertThatThrownBy(cursor::next)
          .isInstanceOf(IOException.class)
          .isNotInstanceOf(BackupSegmentException.class)
          .hasMessageContaining("simulated stream timeout");
    }
  }

  @Test
  void shouldStopAtExactBodyLengthEvenWhenAnotherZstdFrameFollowsImmediately() throws IOException {
    final var first = TestJournals.journal(List.of(1), 1, 1);
    final var second = TestJournals.journal(List.of(1), 2, 2);
    final var obj1 = TestJournals.write(first, BackupSegmentLevel.BROKER, 100);
    final var obj2 = TestJournals.write(second, BackupSegmentLevel.BROKER, 100);
    final int body1Len = (int) BackupSegmentFooter.decode(obj1).bodyLength();
    final int body2Len = (int) BackupSegmentFooter.decode(obj2).bodyLength();

    final var concatenated = new byte[body1Len + body2Len];
    System.arraycopy(obj1, 0, concatenated, 0, body1Len);
    System.arraycopy(obj2, 0, concatenated, body1Len, body2Len);

    final var read = BackupSegment.readAll(new ByteArrayInputStream(concatenated), body1Len);
    assertThat(read).isEqualTo(first);
  }

  @Test
  void shouldMakeCloseIdempotentAndReturnNullAfterCloseOnRecordCursor() throws IOException {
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
    records.close();
    records.close();
    assertThat(records.next()).isNull();
    assertThat(closeCount.get()).isEqualTo(1);
  }

  @Test
  void shouldRejectEntrySplitAcrossTwoZstdFramesOnFullBodyPath() throws IOException {
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var rawEntry = new ByteArrayOutputStream();
    EntryCodec.write(rawEntry, entry);
    final var entryBytes = rawEntry.toByteArray();
    final int split = entryBytes.length / 2;

    // Split one entry across two individually valid checksummed zstd frames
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

    assertThatThrownBy(() -> BackupSegment.readAll(new ByteArrayInputStream(body), body.length))
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @Test
  void shouldRejectZstdFrameWithoutContentChecksumFlagOnBothFullAndRangedPaths()
      throws IOException {
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var bodyOut = new ByteArrayOutputStream();
    try (var noChecksumFrame = new ZstdOutputStreamNoFinalizer(bodyOut)) {
      noChecksumFrame.setChecksum(false);
      EntryCodec.write(noChecksumFrame, entry);
    }
    final var body = bodyOut.toByteArray();

    // 1. Full-body path rejects missing zstd content checksum flag
    assertThatThrownBy(() -> BackupSegment.readAll(new ByteArrayInputStream(body), body.length))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("content checksum");

    // 2. Ranged openFrame path also rejects the same checksum-disabled frame
    final var metaBytes =
        MetadataCodec.encode(
            new BackupSegmentMetadata(
                TestJournals.LOG_ID,
                List.of(new FrameIndexEntry(OptionalLong.of(1), 0)),
                Map.of()));
    final var footerBytes =
        FooterCodec.encode(
            new BackupSegmentFooter(
                TestJournals.HISTORY,
                new IndexRange(1, 1),
                java.util.Optional.of(new PositionRange(1, 1)),
                OptionalLong.of(1_001L),
                body.length,
                (int) Crc32c.of(metaBytes),
                BackupSegmentLevel.BROKER,
                BackupSegmentFooter.FORMAT_VERSION));
    final var fullObj = new ByteArrayOutputStream();
    fullObj.write(body);
    fullObj.write(metaBytes);
    fullObj.write(footerBytes);
    final var objBytes = fullObj.toByteArray();

    final var segment =
        BackupSegment.open(objBytes.length, BackupSegmentPropertyTest.range(objBytes));
    assertThatThrownBy(() -> segment.openFrame(0).readAll())
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("content checksum");
  }

  @Test
  void shouldRejectFrameDeclaringAWindowAboveEightMebibytesAfterAValidFrame() throws IOException {
    // given: a valid frame followed by a checksummed frame declaring a 9 MiB window
    final var journal = TestJournals.journal(List.of(1, 1), 1, 1);
    final var validFrame = zstdFrame(journal.get(0));
    final var oversizedWindowFrame = zstdFrame(journal.get(1));
    // no single-segment or dictionary flags, so the window descriptor directly follows the
    // frame header descriptor; 0x68 declares 2^23 bytes and 0x69 adds 1/8 of that (9 MiB)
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

    // when, then: the full-body path resets the decoder between frames and keeps the limit
    try (var cursor =
        BackupSegment.openEntries(new ByteArrayInputStream(bodyBytes), bodyBytes.length)) {
      assertThat(TestJournals.nextCopy(cursor)).isEqualTo(journal.get(0));
      assertThatThrownBy(cursor::next).isInstanceOf(BackupSegmentException.Corrupt.class);
    }

    // and the ranged paths reject the same frame
    assertThat(segment.openFrame(0).readAll()).containsExactly(journal.get(0));
    assertThatThrownBy(() -> segment.openFrame(1).readAll())
        .isInstanceOf(BackupSegmentException.Corrupt.class);
    try (var cursor = segment.openEntriesFrom(0)) {
      assertThat(TestJournals.nextCopy(cursor)).isEqualTo(journal.get(0));
      assertThatThrownBy(cursor::next).isInstanceOf(BackupSegmentException.Corrupt.class);
    }
  }

  @Test
  void shouldReturnBodyRangeFromTheFrameOpenEntriesFromStartsAt() throws IOException {
    // given: one single-record frame per entry, at positions 1, 2, 3, and 4
    final var journal = TestJournals.journal(List.of(1, 1, 1, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final long bodyLength = segment.footer().bodyLength();
    assertThat(segment.metadata().frameIndex()).hasSize(4);

    // when, then
    assertThat(segment.bodyRangeFrom(-1)).contains(new BackupSegment.ByteRange(0, bodyLength));
    assertThat(segment.bodyRangeFrom(0)).contains(new BackupSegment.ByteRange(0, bodyLength));
    for (int frame = 1; frame < 4; frame++) {
      // afterPosition + 1 is exactly the frame's first position
      final long start = segment.frameRange(frame).offset();
      assertThat(segment.bodyRangeFrom(frame))
          .as("after position %d", frame)
          .contains(new BackupSegment.ByteRange(start, bodyLength - start));
    }
    assertThat(segment.bodyRangeFrom(4)).isEmpty();
    assertThat(segment.bodyRangeFrom(Long.MAX_VALUE)).isEmpty();
  }

  @Test
  void shouldSelectBodyRangeAcrossNonApplicationFramesLikeOpenEntriesFrom() throws IOException {
    // given: frames [initial], [position 1], [configuration], [position 2], [position 3]
    final var journal = TestJournals.journal(List.of(0, 1, 0, 1, 1), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1);
    final var segment = BackupSegment.open(object.length, BackupSegmentPropertyTest.range(object));
    final long bodyLength = segment.footer().bodyLength();
    assertThat(segment.metadata().frameIndex()).hasSize(5);

    for (long afterPosition = -1; afterPosition <= 3; afterPosition++) {
      // when
      final var range = segment.bodyRangeFrom(afterPosition);
      final var expected = segment.openEntriesFrom(afterPosition).readAll();

      // then: streaming the range in one request yields what the ranged cursor reads
      if (expected.isEmpty()) {
        assertThat(range).as("after position %d", afterPosition).isEmpty();
        continue;
      }
      assertThat(range).as("after position %d", afterPosition).isPresent();
      final var offset = (int) range.get().offset();
      final var length = range.get().length();
      assertThat(offset + length).isEqualTo(bodyLength);
      assertThat(
              BackupSegment.openEntries(
                      new ByteArrayInputStream(object, offset, (int) length), length)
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

    // when, then
    assertThat(segment.bodyRangeFrom(Long.MAX_VALUE))
        .contains(new BackupSegment.ByteRange(0, segment.footer().bodyLength()));
  }

  @Test
  void shouldReuseOneEntryViewValidUntilTheNextCall() throws IOException {
    // given
    final var journal = TestJournals.journal(List.of(1, 0, 2), 1, 1);
    final var object = TestJournals.write(journal, BackupSegmentLevel.BROKER, 1 << 20);
    final long bodyLength = BackupSegmentFooter.decode(object).bodyLength();

    try (var cursor = BackupSegment.openEntries(new ByteArrayInputStream(object), bodyLength)) {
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

    // when
    final var rolledUp = new ByteArrayOutputStream();
    try (var writer =
        BackupSegmentWriter.open(
            rolledUp,
            TestJournals.LOG_ID,
            TestJournals.HISTORY,
            BackupSegmentWriter.Options.DEFAULT
                .withLevel(BackupSegmentLevel.ROLLUP)
                .withMaxFrameBytes(1_000))) {
      for (final var object : objects) {
        final long bodyLength = BackupSegmentFooter.decode(object).bodyLength();
        try (var cursor = BackupSegment.openEntries(new ByteArrayInputStream(object), bodyLength)) {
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
  void shouldStreamEntriesLargerThanTheSlabAndRejectTheirTruncation() throws IOException {
    // given: one frame mixing small entries, an entry above the slab, and one above 4 MiB
    final var rng = new Random(0x5E6_0002L);
    final var entries = new ArrayList<BackupSegmentEntry>();
    for (final int length : new int[] {10, 300 * 1024, 20, 5 * 1024 * 1024 + 3, 30}) {
      final var payload = new byte[length];
      rng.nextBytes(payload);
      entries.add(BackupSegmentEntry.create(entries.size() + 1L, -1L, payload));
    }
    final var bodyOut = new ByteArrayOutputStream();
    try (var zstd = new ZstdOutputStreamNoFinalizer(bodyOut)) {
      zstd.setChecksum(true);
      zstd.setWindowLog(ActiveFrame.WINDOW_LOG);
      for (final var entry : entries) {
        EntryCodec.write(zstd, entry);
      }
    }
    final var body = bodyOut.toByteArray();

    // when, then
    assertThat(BackupSegment.readAll(new ByteArrayInputStream(body), body.length))
        .isEqualTo(entries);
    for (final int length : new int[] {body.length / 2, body.length - 1}) {
      assertThatThrownBy(
              () -> BackupSegment.readAll(new ByteArrayInputStream(body, 0, length), length))
          .as("body truncated to %d/%d bytes", length, body.length)
          .isInstanceOf(BackupSegmentException.Corrupt.class);
    }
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
                java.util.Optional.of(positions),
                OptionalLong.of(1_001L),
                body.length,
                (int) Crc32c.of(metadata),
                BackupSegmentLevel.BROKER,
                BackupSegmentFooter.FORMAT_VERSION));
    final var object = new ByteArrayOutputStream();
    object.write(body);
    object.write(metadata);
    object.write(footer);
    return object.toByteArray();
  }

  @Test
  void shouldStreamLargeIncompressibleFramesAndChunkLimitedStreams() throws IOException {
    // Build multi-frame segment whose compressed AND decompressed sizes exceed 64 KiB buffers
    final var rng = new Random(0x5E6_0001L);
    final var entries = new ArrayList<BackupSegmentEntry>();
    for (int i = 0; i < 3; i++) {
      final var randomPayload = new byte[96 * 1024];
      rng.nextBytes(randomPayload);
      entries.add(BackupSegmentEntry.create(i + 1L, -1L, randomPayload));
    }

    // Write directly via EntryCodec + Zstd frames (large incompressible entries > 64 KiB each)
    final var bodyOut = new ByteArrayOutputStream();
    final var frameIndex = new ArrayList<FrameIndexEntry>();
    for (final var entry : entries) {
      frameIndex.add(new FrameIndexEntry(OptionalLong.empty(), bodyOut.size()));
      try (var zstd = new ZstdOutputStreamNoFinalizer(bodyOut)) {
        zstd.setChecksum(true);
        zstd.setWindowLog(ActiveFrame.WINDOW_LOG);
        EntryCodec.write(zstd, entry);
      }
    }
    final var body = bodyOut.toByteArray();
    assertThat(body.length).isGreaterThan(256 * 1024);

    // 1. Full-body streaming over a 3-byte chunk-limited InputStream (splits every 5-byte frame
    // header and forces repeated compressed & decompressed buffer refills and compactions)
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
    assertThat(BackupSegment.readAll(chunked, body.length)).isEqualTo(entries);

    // 2. Ranged single-frame reads over the same > 64 KiB incompressible frames
    final var metaBytes =
        MetadataCodec.encode(new BackupSegmentMetadata(TestJournals.LOG_ID, frameIndex, Map.of()));
    final var footerBytes =
        FooterCodec.encode(
            new BackupSegmentFooter(
                TestJournals.HISTORY,
                new IndexRange(1, entries.size()),
                java.util.Optional.empty(),
                OptionalLong.empty(),
                body.length,
                (int) Crc32c.of(metaBytes),
                BackupSegmentLevel.ROLLUP,
                BackupSegmentFooter.FORMAT_VERSION));
    final var fullObj = new ByteArrayOutputStream();
    fullObj.write(body);
    fullObj.write(metaBytes);
    fullObj.write(footerBytes);
    final var objBytes = fullObj.toByteArray();

    final var segment =
        BackupSegment.open(objBytes.length, BackupSegmentPropertyTest.range(objBytes));
    for (int i = 0; i < entries.size(); i++) {
      assertThat(segment.openFrame(i).readAll()).containsExactly(entries.get(i));
    }
  }

  @Test
  void shouldOpenRealisticMultiFrameRollupsInOneTailGuessFetchAndFallbackWhenLarger()
      throws IOException {
    // At 4 MiB default frames, 512 frames correspond to a ~2 GiB raw L1 rollup segment.
    // Even with UUID cluster & tenant IDs, its metadata + 78-byte footer fit inside TAIL_GUESS
    // (16 KiB) and open in a single range fetch.
    final var realisticLogId =
        new LogId(
            "11111111-2222-3333-4444-555555555555", "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee", 42);
    final var fitsInOneFetch = syntheticSegmentWithFrameCount(realisticLogId, 512);
    final var singleFetchCount = new AtomicInteger();
    final var openedSingle =
        BackupSegment.open(
            fitsInOneFetch.length,
            (offset, length) -> {
              singleFetchCount.incrementAndGet();
              return Arrays.copyOfRange(fitsInOneFetch, (int) offset, (int) (offset + length));
            });
    assertThat(singleFetchCount.get()).isEqualTo(1);
    assertThat(openedSingle.metadata().frameIndex()).hasSize(512);

    // Beyond ~1,010 frames (> 4 GiB raw at 4 MiB/frame), metadata + footer exceed 16 KiB and
    // BackupSegment.open falls back cleanly to two range fetches.
    final var needsTwoFetches = syntheticSegmentWithFrameCount(realisticLogId, 1_100);
    final var twoFetchCount = new AtomicInteger();
    final var openedTwo =
        BackupSegment.open(
            needsTwoFetches.length,
            (offset, length) -> {
              twoFetchCount.incrementAndGet();
              return Arrays.copyOfRange(needsTwoFetches, (int) offset, (int) (offset + length));
            });
    assertThat(twoFetchCount.get()).isEqualTo(2);
    assertThat(openedTwo.metadata().frameIndex()).hasSize(1_100);
  }

  private static byte[] syntheticSegmentWithFrameCount(final LogId logId, final int frameCount)
      throws IOException {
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
                java.util.Optional.of(new PositionRange(1, frameCount * 100L)),
                OptionalLong.of(1_000L),
                bodyLength,
                (int) Crc32c.of(metaBytes),
                BackupSegmentLevel.ROLLUP,
                BackupSegmentFooter.FORMAT_VERSION));
    final var object = new byte[(int) bodyLength + metaBytes.length + footerBytes.length];
    System.arraycopy(metaBytes, 0, object, (int) bodyLength, metaBytes.length);
    System.arraycopy(
        footerBytes, 0, object, (int) bodyLength + metaBytes.length, footerBytes.length);
    return object;
  }
}
