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

import io.camunda.zeebe.journal.file.RecordDataEncoder;
import io.camunda.zeebe.log.format.MalformedLogEntryException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

final class EntryCodecTest {

  @Test
  void shouldCopyFactoryInputIntoEntryOwnedBytes() throws IOException {
    // given
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var arraySource = TestJournals.bytes(entry.serializedRecord());
    final var directSource = new UnsafeBuffer(arraySource.clone());

    // when
    final var fromArray = BackupSegmentEntry.fromSerialized(arraySource);
    final var fromDirect = BackupSegmentEntry.fromSerialized(directSource);
    arraySource[0] ^= (byte) 0xFF;
    directSource.putByte(0, (byte) (directSource.getByte(0) ^ 0xFF));

    // then
    assertThat(fromArray).isEqualTo(entry);
    assertThat(fromDirect).isEqualTo(entry);
    assertThat(entry.copy()).isSameAs(entry);
    assertThat(EntryCodec.read(new ByteArrayInputStream(encodeEntry(entry)))).isEqualTo(entry);
  }

  @Test
  void shouldEncodeEntryAsLittleEndianLengthFollowedByRecordData() throws IOException {
    // given
    final var entry = TestJournals.journal(List.of(1), 1, 1).getFirst();
    final var recordData = TestJournals.bytes(entry.serializedRecord());

    // when
    final var encoded = encodeEntry(entry);

    // then
    assertThat(encoded).hasSize(EntryCodec.ENTRY_HEADER_LENGTH + recordData.length);
    assertThat(ByteBuffer.wrap(encoded, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt())
        .isEqualTo(recordData.length);
    assertThat(Arrays.copyOfRange(encoded, 4, encoded.length)).isEqualTo(recordData);
  }

  @Test
  void shouldRejectUndersizedRecordDataBlockLength() throws IOException {
    // given - >=28-byte RecordData whose acting blockLength is 0 (< 16)
    final var raftPayload = "private-record-payload".getBytes(StandardCharsets.UTF_8);
    final var undersized =
        ByteBuffer.allocate(8 + 4 + raftPayload.length).order(ByteOrder.LITTLE_ENDIAN);
    undersized
        .putShort((short) 0)
        .putShort((short) RecordDataEncoder.TEMPLATE_ID)
        .putShort((short) RecordDataEncoder.SCHEMA_ID)
        .putShort((short) 1)
        .putInt(raftPayload.length)
        .put(raftPayload);
    final var padded = Arrays.copyOf(undersized.array(), Math.max(28, undersized.array().length));
    final var encoded = encodeEntry(new BackupSegmentEntry(1, -1, padded, 0, 0));

    // when / then
    assertThatThrownBy(() -> BackupSegmentEntry.fromSerialized(padded))
        .isInstanceOf(MalformedLogEntryException.class)
        .hasMessageContaining("block");
    assertThatThrownBy(() -> EntryCodec.read(new ByteArrayInputStream(encoded)))
        .isInstanceOf(BackupSegmentException.Corrupt.class)
        .hasMessageContaining("Malformed journal RecordData")
        .hasMessageNotContaining("private-record-payload")
        .cause()
        .hasMessageNotContaining("private-record-payload");
  }

  @Test
  void shouldDecodeExtendedRecordDataBlock() {
    // given - future v2 RecordData block with 8 extra fixed bytes
    final var raftPayload = TestJournals.initialEntry();
    final var extendedRecordData =
        TestJournals.encodeCustomVersionRecordData(42, -1L, raftPayload, 2, 8);

    // when
    final var entry = BackupSegmentEntry.fromSerialized(extendedRecordData);

    // then
    assertThat(entry.index()).isEqualTo(42);
    assertThat(entry.asqn()).isEqualTo(-1L);
    assertThat(TestJournals.bytes(entry.data())).isEqualTo(raftPayload);
    assertThat(TestJournals.bytes(entry.serializedRecord())).isEqualTo(extendedRecordData);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("corruptEntries")
  void shouldRejectCorruptEntry(final String description, final byte[] bytes) {
    // given / when / then
    assertThatThrownBy(() -> EntryCodec.read(new ByteArrayInputStream(bytes)))
        .as(description)
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @Test
  void shouldReturnNullOnEmptyStream() throws IOException {
    // given
    final var empty = new ByteArrayInputStream(new byte[0]);

    // when
    final var entry = EntryCodec.read(empty);

    // then
    assertThat(entry).isNull();
  }

  @Test
  void shouldRejectEveryTruncationOfEncodedEntry() throws IOException {
    // given
    final var valid = encodeEntry(TestJournals.journal(List.of(2), 1, 1).getFirst());

    // when / then
    for (int length = 1; length < valid.length; length++) {
      final var truncated = new ByteArrayInputStream(valid, 0, length);
      assertThatThrownBy(() -> EntryCodec.read(truncated))
          .as("entry truncated to %d/%d bytes", length, valid.length)
          .isInstanceOf(BackupSegmentException.Corrupt.class);
    }
  }

  @Test
  void shouldReadPayloadAboveFourMebibytes() throws IOException {
    // given - payload above the 4 MiB direct-read threshold exercises the large-payload path
    final var entry = largePayloadEntry(7, 5 * 1024 * 1024 + 3);
    final var encoded = encodeEntry(entry);

    // when
    final var decoded = EntryCodec.read(new ByteArrayInputStream(encoded));

    // then
    assertThat(decoded).isEqualTo(entry);
  }

  @ParameterizedTest
  @ValueSource(
      ints = {
        EntryCodec.ENTRY_HEADER_LENGTH + 1024, // inside the first 4 MiB
        EntryCodec.ENTRY_HEADER_LENGTH + 4 * 1024 * 1024 + 1024, // after the first 4 MiB
        -1 // one byte short of EOF
      })
  void shouldRejectTruncatedPayloadAboveFourMebibytes(final int cutLength) throws IOException {
    // given
    final var encoded = encodeEntry(largePayloadEntry(7, 5 * 1024 * 1024 + 3));
    final int truncatedLength = cutLength < 0 ? encoded.length - 1 : cutLength;

    // when / then
    assertThatThrownBy(() -> EntryCodec.read(new ByteArrayInputStream(encoded, 0, truncatedLength)))
        .isInstanceOf(BackupSegmentException.Corrupt.class);
  }

  @ParameterizedTest
  @ValueSource(ints = {Integer.MAX_VALUE, 4093, 7})
  void shouldReadEntriesAcrossSlabBoundariesReusingSingleView(final int maxReadBytes)
      throws IOException {
    // given - small entries, slab-crossing entries, and entries larger than the slab
    final var entries = new ArrayList<BackupSegmentEntry>();
    final int[] payloadLengths = {
      10,
      EntryCodec.SLAB_LENGTH / 2,
      EntryCodec.SLAB_LENGTH / 2,
      3 * EntryCodec.SLAB_LENGTH,
      100,
      5 * 1024 * 1024,
      EntryCodec.SLAB_LENGTH - 64,
      20
    };
    for (int i = 0; i < payloadLengths.length; i++) {
      final var payload = new byte[payloadLengths[i]];
      Arrays.fill(payload, (byte) i);
      entries.add(BackupSegmentEntry.create(i + 1, -1L, payload));
    }
    final var stream = new ByteArrayOutputStream();
    final var entryWriter = new EntryCodec.Writer();
    for (final var entry : entries) {
      entryWriter.write(stream, entry.serializedRecord());
    }
    final var encoded = stream.toByteArray();
    final var in = new ByteArrayInputStream(encoded);
    final EntryCodec.Source source = (b, off, len) -> in.read(b, off, Math.min(len, maxReadBytes));
    final var reader = new EntryCodec.Reader();
    final var decoded = new ArrayList<BackupSegmentEntry>();
    final var seenViews = new HashSet<BackupSegmentEntryView>();

    // when
    for (BackupSegmentEntryView entry; (entry = reader.read(source)) != null; ) {
      seenViews.add(entry);
      decoded.add(entry.copy());
    }

    // then
    assertThat(decoded).isEqualTo(entries);
    assertThat(seenViews).hasSize(1);
  }

  @Test
  void shouldClearExpiredViewAtEofAfterLargePayloads() throws IOException {
    // given
    final int largePayloadSize = 4 * 1024 * 1024 + 64 * 1024;
    final var payload1 = new byte[largePayloadSize];
    payload1[0] = 1;
    final var payload2 = new byte[largePayloadSize];
    payload2[0] = 2;
    final var first = BackupSegmentEntry.create(1, -1L, payload1);
    final var second = BackupSegmentEntry.create(2, -1L, payload2);
    final var raw = new ByteArrayOutputStream();
    EntryCodec.write(raw, first);
    EntryCodec.write(raw, second);
    final var reader = new EntryCodec.Reader();
    final var in = new ByteArrayInputStream(raw.toByteArray());

    // when
    final var view1 = reader.read(in::read);
    final var view2 = reader.read(in::read);
    final var secondCopy = view2.copy();
    final var atEof = reader.read(in::read);

    // then
    assertThat(view1).isNotNull();
    assertThat(view2).isSameAs(view1);
    assertThat(secondCopy).isEqualTo(second);
    assertThat(atEof).isNull();
    assertThat(view1.serializedRecord().capacity()).isZero();
    assertThat(view1.data().capacity()).isZero();
  }

  private static Stream<Arguments> corruptEntries() throws IOException {
    final var valid = encodeEntry(TestJournals.journal(List.of(2), 1, 1).getFirst());
    final var raftPayload = TestJournals.initialEntry();
    final var negativeIndexRecord =
        TestJournals.encodeCustomVersionRecordData(-1, -1L, raftPayload, 2, 0);
    final var wrongTemplateRecord =
        TestJournals.encodeCustomVersionRecordData(1, -1L, raftPayload, 2, 0);
    ByteBuffer.wrap(wrongTemplateRecord).order(ByteOrder.LITTLE_ENDIAN).putShort(2, (short) 99);

    return Stream.of(
        Arguments.of("negative record length", mutate(valid, b -> b.putInt(0, -1))),
        Arguments.of("record length below v1 minimum", mutate(valid, b -> b.putInt(0, 27))),
        Arguments.of(
            "record length above v1 maximum",
            mutate(valid, b -> b.putInt(0, EntryCodec.MAX_RECORD_DATA_LENGTH + 1))),
        Arguments.of(
            "record length beyond the stream", mutate(valid, b -> b.putInt(0, 200 * 1024 * 1024))),
        Arguments.of(
            "negative journal index",
            encodeEntry(new BackupSegmentEntry(-1, -1, negativeIndexRecord, 0, 0))),
        Arguments.of(
            "malformed RecordData",
            encodeEntry(new BackupSegmentEntry(1, -1, wrongTemplateRecord, 0, 0))));
  }

  private static BackupSegmentEntry largePayloadEntry(final long index, final int size) {
    final var payload = new byte[size];
    for (int i = 0; i < payload.length; i++) {
      payload[i] = (byte) (i * 31 + (i >>> 13));
    }
    return BackupSegmentEntry.create(index, -1L, payload);
  }

  private static byte[] encodeEntry(final BackupSegmentEntry entry) throws IOException {
    final var out = new ByteArrayOutputStream();
    EntryCodec.write(out, entry);
    return out.toByteArray();
  }

  private static byte[] mutate(final byte[] bytes, final Consumer<ByteBuffer> mutation) {
    final var copy = bytes.clone();
    mutation.accept(ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN));
    return copy;
  }
}
