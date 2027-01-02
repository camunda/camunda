/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static io.camunda.zeebe.backup.common.BackupSegmentMetadataKeys.MARKER_INDEX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.log.BackupLogException;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.log.MarkerIndex.Marker;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.record.MessageHeaderEncoder;
import io.camunda.zeebe.protocol.record.RecordMetadataEncoder;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.management.CheckpointIntent;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.util.buffer.BufferWriter;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

final class MarkerIndexTest {
  private static final LogId LOG = new LogId("cluster", "tenant", 1);
  private static final UUID HISTORY = UUID.randomUUID();
  private static final int HEADER = MessageHeaderEncoder.ENCODED_LENGTH;
  private static final int INDEX_HEADER_BYTES = 28;
  private static final int ROW_BYTES = 36;
  private static final int INTENT_END =
      RecordMetadataEncoder.intentEncodingOffset() + RecordMetadataEncoder.intentEncodingLength();
  @TempDir Path dir;
  private final FakeJournal journal = new FakeJournal();
  private final CountingStore store = new CountingStore();

  @ParameterizedTest
  @ValueSource(longs = {-1, -2})
  void shouldSelectOnlyCountedCreatedEventsAndRestoreToCreateAcrossOverlaps(
      final long unstampedTimestamp) throws IOException {
    // given - the command precedes both the event and its uploaded object
    checkpoint(
        10,
        CheckpointIntent.CREATE,
        new CheckpointRecord().setCheckpointId(42).setCheckpointType(CheckpointType.MARKER));
    checkpoint(11, CheckpointIntent.IGNORED, marker(41, 99));
    checkpoint(12, CheckpointIntent.CREATED, marker(42, 100));
    checkpoint(13, CheckpointIntent.CREATED, marker(43, 101).setNumberOfPartitions(0));
    checkpoint(
        14, CheckpointIntent.CREATED, marker(44, 102).setCheckpointTimestamp(unstampedTimestamp));
    checkpoint(
        15,
        CheckpointIntent.CREATED,
        marker(45, 103).setCheckpointType(CheckpointType.MANUAL_BACKUP));
    checkpoint(16, CheckpointIntent.CREATED, marker(46, 104));
    upload(10, 11);
    final var segment = upload(12, 13);
    upload(12, 16);

    // when / then - event index, not target position, selects the slice
    final var first = new Marker(12, 42, 100, 1234, 3);
    final var second = new Marker(16, 46, 104, 1234, 3);
    assertThat(markers(10, 16)).containsExactly(first, second);
    assertThat(markers(12, 12)).containsExactly(first);
    assertThat(markers(13, 15)).isEmpty();
    assertThat(store.bodyReads).isZero();
    assertThat(segment.metadata().unknown().get(0x7001))
        .containsExactly(ByteBuffer.allocate(Long.BYTES).putLong(9).array());

    // Same journal in an old object, no index.
    store.deletePrefix(LOG.segmentsPrefix(HISTORY));
    write(10, 16, Map.of());
    assertThat(markers(10, 16)).containsExactly(first, second);
    assertThat(store.bodyReads).isOne();
  }

  @Test
  void shouldReadOnlyTheUncoveredSuffixOfAnOverlappingLegacyObject() throws IOException {
    // given
    journal.appendApplication(1, 91, 1);
    checkpoint(2, CheckpointIntent.CREATED, marker(1, 91));
    checkpoint(3, CheckpointIntent.CREATED, marker(2, 92));
    checkpoint(4, CheckpointIntent.CREATED, marker(3, 93));
    upload(1, 2);
    write(1, 4, Map.of());

    // when / then
    assertThat(markers(1, 3)).extracting(Marker::checkpointId).containsExactly(1L, 2L);
    assertThat(store.bodyReads).isOne();
  }

  @ParameterizedTest
  @ValueSource(ints = {257, 520})
  void shouldScanAllMarkersWhenIndexOverflows(final int total) throws IOException {
    // given
    for (int i = 1; i <= total; i++) {
      checkpoint(i, CheckpointIntent.CREATED, marker(i, i));
    }
    // when
    final var full = upload(1, 256);
    assertThat(full.metadata().unknown().get(0x7002)).hasSize(9244);
    assertThat(markers(1, 256)).hasSize(256);
    assertThat(store.bodyReads).isZero();
    store.deletePrefix(LOG.segmentsPrefix(HISTORY));
    final var segment = upload(1, total);
    // then - records total count and representative subset, while streamMarkers still reads all
    final var sampled =
        ByteBuffer.wrap(segment.metadata().unknown().get(MARKER_INDEX))
            .order(ByteOrder.LITTLE_ENDIAN);
    assertThat(sampled.getLong()).isEqualTo(1L);
    assertThat(sampled.getLong()).isEqualTo(total);
    assertThat(sampled.getLong()).isEqualTo(total);
    final int rowCount = sampled.getInt();
    assertThat(rowCount).isBetween(128, 256);
    assertThat(sampled.remaining()).isEqualTo(rowCount * ROW_BYTES);
    long previous = 0L;
    while (sampled.hasRemaining()) {
      final long index = sampled.getLong();
      final long id = sampled.getLong();
      final long position = sampled.getLong();
      assertThat(index).isBetween(previous + 1, (long) total);
      assertThat(id).isEqualTo(index);
      assertThat(position).isEqualTo(index);
      assertThat(sampled.getLong()).isEqualTo(1234L);
      assertThat(sampled.getInt()).isEqualTo(3);
      previous = index;
    }
    assertThat(previous).isGreaterThan(total / 2);
    assertThat(markers(1, total)).hasSize(total).endsWith(new Marker(total, total, total, 1234, 3));
    assertThat(store.bodyReads).isOne();
  }

  @Test
  void shouldAnswerEmptyFromMetadataWhenZeroMarkers() throws IOException {
    // given
    journal.appendApplications(1, 3);

    // when
    final var segment = upload(1, 3);

    // then
    final var index =
        ByteBuffer.wrap(segment.metadata().unknown().get(MARKER_INDEX))
            .order(ByteOrder.LITTLE_ENDIAN);
    assertThat(index.capacity()).isEqualTo(INDEX_HEADER_BYTES);
    assertThat(index.getLong()).isEqualTo(1L);
    assertThat(index.getLong()).isEqualTo(3L);
    assertThat(index.getLong()).isZero();
    assertThat(index.getInt()).isZero();
    assertThat(markers(1, 3)).isEmpty();
    assertThat(store.bodyReads).isZero();
  }

  @ParameterizedTest
  @ValueSource(longs = {10L, -1L})
  void shouldScanBodyWhenTotalCountDoesNotMatchRows(final long totalCount) throws IOException {
    // given - e.g. a writer that kept a subset of markers
    final var index = uploadThreeMarkers();
    index.putLong(2 * Long.BYTES, totalCount);

    // when / then
    assertSliceFromBody(index.array());
  }

  @Test
  void shouldIgnorePartialIndexesEvenWithValidMetadataChecksums() throws IOException {
    // given - a truncated index and an index copied from a shorter object
    checkpoint(1, CheckpointIntent.CREATED, marker(1, 1));
    checkpoint(2, CheckpointIntent.CREATED, marker(2, 2));
    final var prefix = upload(1, 1).metadata().unknown().get(MARKER_INDEX);
    final var complete = upload(1, 2).metadata().unknown().get(MARKER_INDEX);
    final var badLastRow = complete.clone();
    Arrays.fill(badLastRow, badLastRow.length - Integer.BYTES, badLastRow.length, (byte) 0);
    for (final var partial : List.of(prefix, Arrays.copyOf(complete, prefix.length), badLastRow)) {
      store.deletePrefix(LOG.segmentsPrefix(HISTORY));
      write(1, 2, Map.of(MARKER_INDEX, partial));
      // when / then
      assertThat(markers(1, 2)).extracting(Marker::checkpointId).containsExactly(1L, 2L);
    }
    assertThat(store.bodyReads).isEqualTo(3);
  }

  @ParameterizedTest
  @CsvSource({"-1, 1, 1234", "1, 0, 1234", "1, 91, 1234", "1, 1, -1"})
  void shouldScanBodyForInvalidIndexedMarker(
      final long id, final long position, final long timestamp) throws IOException {
    // given - the event at position 91 must refer to an earlier command
    checkpoint(1, CheckpointIntent.CREATED, marker(1, 1));
    final var index = upload(1, 1).metadata().unknown().get(MARKER_INDEX);
    final var row = ByteBuffer.wrap(index).order(ByteOrder.LITTLE_ENDIAN);
    row.position(INDEX_HEADER_BYTES + Long.BYTES); // index header and event index
    row.putLong(id).putLong(position).putLong(timestamp);
    store.deletePrefix(LOG.segmentsPrefix(HISTORY));
    write(1, 1, Map.of(MARKER_INDEX, index));

    // when / then
    assertThat(markers(1, 1)).containsExactly(new Marker(1, 1, 1, 1234, 3));
    assertThat(store.bodyReads).isOne();
  }

  @ParameterizedTest
  @CsvSource({"0, 0", "2, 4", "2, 1"})
  void shouldScanBodyForOutOfBoundsOrDecreasingEventIndex(final int row, final long eventIndex)
      throws IOException {
    // given
    final var index = uploadThreeMarkers();
    index.putLong(INDEX_HEADER_BYTES + row * ROW_BYTES, eventIndex);

    // when / then
    assertSliceFromBody(index.array());
  }

  @Test
  void shouldScanBodyBeforeEmittingMarkersWhenAnUnrequestedRowIsInvalid() throws IOException {
    // given - only the partition count of the third marker is invalid
    final var index = uploadThreeMarkers();
    index.putInt(index.limit() - Integer.BYTES, 0);

    // when / then
    assertSliceFromBody(index.array());
  }

  @Test
  void shouldScanBodyForTruncatedIndexHeader() throws IOException {
    // given
    final var index = uploadThreeMarkers();

    // when / then
    assertSliceFromBody(Arrays.copyOf(index.array(), INDEX_HEADER_BYTES - 1));
  }

  @Test
  void shouldScanBodyForNegativeRowCount() throws IOException {
    // given
    final var index = uploadThreeMarkers();
    index.putInt(INDEX_HEADER_BYTES - Integer.BYTES, -1);

    // when / then
    assertSliceFromBody(index.array());
  }

  @Test
  void shouldScanBodyForTooManyRowsEvenWhenThePayloadMatchesTheCount() throws IOException {
    // given - repeat the last row since multiple markers can share a Raft index
    final var index = uploadThreeMarkers();
    final var count = 257;
    final var oversized =
        ByteBuffer.allocate(INDEX_HEADER_BYTES + count * ROW_BYTES).order(ByteOrder.LITTLE_ENDIAN);
    oversized
        .put(index.array())
        .putLong(2 * Long.BYTES, count)
        .putInt(INDEX_HEADER_BYTES - Integer.BYTES, count);
    while (oversized.hasRemaining()) {
      oversized.put(index.array(), index.limit() - ROW_BYTES, ROW_BYTES);
    }

    // when / then
    assertSliceFromBody(oversized.array());
  }

  private ByteBuffer uploadThreeMarkers() throws IOException {
    checkpoint(1, CheckpointIntent.CREATED, marker(1, 1));
    checkpoint(2, CheckpointIntent.CREATED, marker(2, 2));
    checkpoint(3, CheckpointIntent.CREATED, marker(3, 3));
    final var index = upload(1, 3).metadata().unknown().get(MARKER_INDEX);
    assertFirstTwoMarkers();
    assertThat(store.bodyReads).isZero();
    store.deletePrefix(LOG.segmentsPrefix(HISTORY));
    return ByteBuffer.wrap(index).order(ByteOrder.LITTLE_ENDIAN);
  }

  private void assertSliceFromBody(final byte[] index) throws IOException {
    write(1, 3, Map.of(MARKER_INDEX, index));
    assertFirstTwoMarkers();
    assertThat(store.bodyReads).isOne();
  }

  private void assertFirstTwoMarkers() {
    assertThat(markers(1, 2))
        .containsExactly(new Marker(1, 1, 1, 1234, 3), new Marker(2, 2, 2, 1234, 3));
  }

  @Test
  void shouldIndexZeroIdAndTimestampWithMetadataEndingAtIntent() throws IOException {
    // given
    journal.appendRecord(
        1,
        91,
        9999,
        metadata(INTENT_END, HEADER + INTENT_END),
        marker(0, 90).setCheckpointTimestamp(0));

    // when
    upload(1, 1);

    // then
    assertThat(markers(1, 1)).containsExactly(new Marker(1, 0, 90, 0, 3));
    assertThat(store.bodyReads).isZero();
  }

  private static List<BufferWriter> invalidMetadata() {
    return List.of(
        metadata(INTENT_END, HEADER - 1),
        metadata(INTENT_END, HEADER),
        metadata(INTENT_END - 1, HEADER + INTENT_END),
        metadata(INTENT_END + 1, HEADER + INTENT_END),
        invalidRecordType(RecordType.NULL_VAL.value()),
        invalidRecordType(42));
  }

  private static BufferWriter invalidRecordType(final int rawType) {
    final var buffer = new ExpandableArrayBuffer();
    final var metadata = checkpointMetadata(CheckpointIntent.CREATED);
    metadata.write(buffer, 0);
    // Encoding SBE_UNKNOWN directly would write the same byte as NULL_VAL.
    buffer.putByte(HEADER + RecordMetadataEncoder.recordTypeEncodingOffset(), (byte) rawType);
    return new DirectBufferWriter(buffer, 0, metadata.getLength());
  }

  @ParameterizedTest(name = "invalid metadata {index}")
  @MethodSource("invalidMetadata")
  void shouldOmitIndexAndSkipInvalidMetadataDuringScan(final BufferWriter metadata)
      throws IOException {
    assertScanSkipsUnreadableRecord(metadata, marker(2, 2));
  }

  private static BufferWriter metadata(final int blockLength, final int metadataLength) {
    final var buffer = new ExpandableArrayBuffer();
    checkpointMetadata(CheckpointIntent.CREATED).write(buffer, 0);
    new MessageHeaderEncoder().wrap(buffer, 0).blockLength(blockLength);
    return new DirectBufferWriter(buffer, 0, metadataLength);
  }

  private static List<BufferWriter> invalidValues() {
    return List.of(
        marker(2, 2).setSnapshotId("x".repeat(64 * 1024)),
        // An empty MessagePack map followed by a reserved byte.
        new DirectBufferWriter(new UnsafeBuffer(new byte[] {(byte) 0x80, (byte) 0xc1})),
        new DirectBufferWriter(
            new UnsafeBuffer(MsgPackConverter.convertToMsgPack("{\"type\":\"private-data\"}"))));
  }

  @ParameterizedTest(name = "invalid checkpoint {index}")
  @MethodSource("invalidValues")
  void shouldOmitIndexAndSkipInvalidCheckpointDuringScan(final BufferWriter invalid)
      throws IOException {
    assertScanSkipsUnreadableRecord(checkpointMetadata(CheckpointIntent.CREATED), invalid);
  }

  private void assertScanSkipsUnreadableRecord(
      final BufferWriter metadata, final BufferWriter value) throws IOException {
    // given
    checkpoint(1, CheckpointIntent.CREATED, marker(1, 1));
    journal.appendRecord(2, 92, 9999, metadata, value);
    checkpoint(3, CheckpointIntent.CREATED, marker(3, 3));

    // when
    final var segment = upload(1, 3);

    // then
    assertThat(segment.metadata().unknown()).doesNotContainKey(MARKER_INDEX);
    assertThat(markers(1, 3))
        .containsExactly(new Marker(1, 1, 1, 1234, 3), new Marker(3, 3, 3, 1234, 3));
  }

  @Test
  void shouldRejectInvalidMarkerIndexRanges() {
    // when / then
    assertThatThrownBy(() -> markers(0, 1)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> markers(2, 1)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldFailOnMissingCoverageOrCorruptFallbackBody() throws IOException {
    // given
    checkpoint(2, CheckpointIntent.CREATED, marker(2, 2));
    final var key = write(2, 2, Map.of());
    // when / then
    assertThatThrownBy(() -> markers(1, 2))
        .isInstanceOf(BackupLogException.class)
        .hasMessageContaining("index 1");
    final var bytes = store.get(key).orElseThrow();
    bytes[0] ^= 1;
    store.put(key, bytes);
    assertThatThrownBy(() -> markers(2, 2))
        .isInstanceOf(BackupLogException.class)
        .hasMessageContaining("corrupt");
  }

  @Test
  void shouldReadIndexedMarkersWithoutTouchingCorruptBody() throws IOException {
    // given - an indexed segment whose compressed body is corrupted
    checkpoint(
        10,
        CheckpointIntent.CREATE,
        new CheckpointRecord().setCheckpointId(42).setCheckpointType(CheckpointType.MARKER));
    checkpoint(11, CheckpointIntent.CREATED, marker(42, 100));
    final var segment = upload(10, 11);
    assertThat(segment.metadata().unknown()).containsKey(MARKER_INDEX);
    final var key = store.list(LOG.segmentsPrefix(HISTORY), null, 10).getFirst().key();
    final var bytes = store.get(key).orElseThrow();
    bytes[0] ^= 1;
    store.put(key, bytes);

    // when / then - reads only from the marker index without falling back to the corrupt body
    assertThat(markers(10, 11)).containsExactly(new Marker(11, 42, 100, 1234, 3));
    assertThat(store.bodyReads).isZero();
  }

  private List<Marker> markers(final long from, final long to) {
    final var result = new ArrayList<Marker>();
    new BackupLogView(store).streamMarkers(LOG, HISTORY, from, to, result::add);
    return result;
  }

  private static CheckpointRecord marker(final long id, final long position) {
    return new CheckpointRecord()
        .setCheckpointType(CheckpointType.MARKER)
        .setCheckpointId(id)
        .setCheckpointPosition(position)
        .setCheckpointTimestamp(1234)
        .setNumberOfPartitions(3);
  }

  private void checkpoint(
      final long index, final CheckpointIntent intent, final BufferWriter value) {
    journal.appendRecord(
        index,
        index + 90,
        intent == CheckpointIntent.CREATE ? 1234 : 9999,
        checkpointMetadata(intent),
        value);
  }

  private static RecordMetadata checkpointMetadata(final CheckpointIntent intent) {
    return new RecordMetadata()
        .recordType(intent.isEvent() ? RecordType.EVENT : RecordType.COMMAND)
        .valueType(ValueType.CHECKPOINT)
        .intent(intent);
  }

  private BackupSegment upload(final long first, final long last) throws IOException {
    try (final var compressor =
            BackupCompressor.create(
                BackupCompressionBudget.withConcurrency(1), () -> null, 1, "marker-test-");
        final var reader = journal.openReader()) {
      final var uploader =
          new BackupSegmentUploader(
              store, compressor, dir, LogUploader.Options.DEFAULT.withMaxFrameBytes(1024));
      reader.seek(first);
      final var object = uploader.upload(reader, first, last, LOG, HISTORY, OptionalLong.of(9));
      return BackupSegment.open(
          object.compressedBytes(),
          (offset, length) ->
              store.getRange(object.key(), offset, Math.toIntExact(length)).orElseThrow());
    }
  }

  private String write(final long first, final long last, final Map<Integer, byte[]> extra)
      throws IOException {
    final var out = new ByteArrayOutputStream();
    try (final var writer =
        BackupSegmentWriter.open(
            out, LOG, HISTORY, BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(extra))) {
      for (long i = first; i <= last; i++) {
        writer.append(journal.serializedRecord(i));
      }
      writer.finish();
    }
    final var key = BackupSegmentKey.random(LOG, HISTORY, last).key();
    store.put(key, out.toByteArray());
    return key;
  }

  private static final class CountingStore extends ForwardingObjectStore {
    private int bodyReads;

    private CountingStore() {
      super(new InMemoryObjectStore());
    }

    @Override
    public Optional<InputStream> openRange(final String key, final long offset, final long length) {
      bodyReads++;
      return super.openRange(key, offset, length);
    }
  }
}
