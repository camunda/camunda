/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.records;

import io.camunda.zeebe.log.format.MalformedLogEntryException;
import io.camunda.zeebe.log.format.RawLogRecord;
import io.camunda.zeebe.log.format.RawLogRecordCursor;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.value.UnknownEnumValueException;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.CopiedRecord;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import io.camunda.zeebe.protocol.record.MessageHeaderDecoder;
import io.camunda.zeebe.protocol.record.RecordMetadataDecoder;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Pull-based reader decoding records of a partition's replicated log from any {@link
 * RawLogRecordCursor} (such as {@link io.camunda.zeebe.log.format.RaftEntry#records()}, {@link
 * RawLogRecord#readFrom}, or a backup segment reader for {@code .seg} objects) as well as
 * individual {@link RawLogRecord}s.
 *
 * <p>Callers open a reader with {@link #open(int, RawLogRecordCursor)} and drive pacing, filtering,
 * and early termination directly via {@link #next()}. The returned {@link LogRecordView} is reused
 * across calls so callers can inspect SBE {@code RecordMetadata} headers before paying for byte
 * copies or MsgPack deserialization. Use {@link LogRecordView#asMap()} to inspect values without a
 * typed decoder. {@link #readAll(int, RawLogRecordCursor)} eagerly decodes every record into a
 * self-contained {@link List} and closes the cursor.
 *
 * <p>Records whose {@link ValueType} this reader does not recognize are returned as {@link
 * LogRecord.Unknown} with a copy of their unvalidated value payload. Records of a known {@link
 * ValueType} written by a strictly newer broker version whose MsgPack payload contains an
 * unrecognized enum constant also decode to {@link LogRecord.Unknown}. Unsupported pre-8.3 metadata
 * versions ({@code < 3}), truncated slices, or corrupted metadata/MsgPack payloads (including
 * unrecognized enum constants from this or an older broker version) throw {@link
 * MalformedLogEntryException}.
 *
 * @param <E> checked exception thrown by the underlying {@link RawLogRecordCursor}, or {@link
 *     RuntimeException} for unchecked cursors
 */
public final class LogRecordReader<E extends Exception> implements AutoCloseable {

  // RecordMetadata v0-v2 (pre-8.3) placed rejectionType before brokerVersion; v3+ matches the
  // current generated RecordMetadataDecoder field layout.
  private static final int MIN_SUPPORTED_METADATA_VERSION =
      RecordMetadataDecoder.recordVersionSinceVersion();
  // The v3 fixed fields end with rejectionType; newer versions only append fields after it.
  private static final int MIN_SUPPORTED_METADATA_BLOCK_LENGTH =
      RecordMetadataDecoder.rejectionTypeEncodingOffset()
          + RecordMetadataDecoder.rejectionTypeEncodingLength();

  private static final Comparator<VersionInfo> VERSION_ORDER =
      Comparator.comparingInt(VersionInfo::getMajorVersion)
          .thenComparingInt(VersionInfo::getMinorVersion)
          .thenComparingInt(VersionInfo::getPatchVersion);

  private final RawLogRecordCursor<E> source;
  private final FlyweightLogRecordView view;
  private boolean closed;

  private LogRecordReader(final int partitionId, final RawLogRecordCursor<E> source) {
    this.source = Objects.requireNonNull(source, "source");
    view = new FlyweightLogRecordView(partitionId);
  }

  /**
   * Opens a pull-based {@link LogRecordReader} over any {@link RawLogRecordCursor}. Closing the
   * returned reader closes {@code source}.
   */
  public static <E extends Exception> LogRecordReader<E> open(
      final int partitionId, final RawLogRecordCursor<E> source) {
    return new LogRecordReader<>(partitionId, source);
  }

  /**
   * Advances to the next record, or returns {@code null} when no more records remain or this reader
   * has been closed.
   *
   * <p>The returned {@link LogRecordView} is reused across calls; call {@link
   * LogRecordView#decode()} to obtain a self-contained {@link LogRecord} before advancing or
   * closing this reader.
   *
   * @throws MalformedLogEntryException if the next record or its metadata header is invalid,
   *     truncated, or uses an unsupported pre-8.3 metadata version
   * @throws E if reading from the underlying cursor fails
   */
  public @Nullable LogRecordView next() throws E {
    if (closed) {
      return null;
    }
    final var rawRecord = source.next();
    if (rawRecord == null) {
      return null;
    }
    view.wrap(rawRecord);
    return view;
  }

  /** Closes the underlying {@link RawLogRecordCursor}. Subsequent calls are no-ops. */
  @Override
  public void close() throws E {
    if (!closed) {
      closed = true;
      source.close();
    }
  }

  /** Eagerly decodes all remaining records from {@code source} and closes it. */
  public static <E extends Exception> List<LogRecord> readAll(
      final int partitionId, final RawLogRecordCursor<E> source) throws E {
    final var records = new ArrayList<LogRecord>();
    try (var reader = open(partitionId, source)) {
      for (LogRecordView current; (current = reader.next()) != null; ) {
        records.add(current.decode());
      }
    }
    return records;
  }

  /**
   * Decodes one {@link RawLogRecord} into a self-contained {@link LogRecord}. Unrecognized value
   * types retain their bytes without parsing the payload.
   *
   * @throws MalformedLogEntryException if the metadata is invalid or unsupported (pre-8.3), or the
   *     payload of a known value type is corrupt
   */
  public static LogRecord decode(final int partitionId, final RawLogRecord record) {
    final var headerDecoder = new MessageHeaderDecoder();
    final var metadataDecoder = new RecordMetadataDecoder();
    wrapAndValidate(record, headerDecoder, metadataDecoder);
    return decodeFromWrapped(partitionId, record, metadataDecoder);
  }

  /**
   * Validates the metadata and decodes the value as a self-contained map without constructing a
   * typed record. Nested maps, lists, binary fields ({@code byte[]}) and nulls are preserved.
   * Integers decode as {@code Integer}, {@code Long}, or {@code BigInteger} depending on size, and
   * floating-point values as {@code Double}.
   *
   * @throws MalformedLogEntryException if the metadata is invalid or the value is not a valid
   *     MsgPack map
   */
  public static Map<String, @Nullable Object> asMap(final RawLogRecord record) {
    wrapAndValidate(record, new MessageHeaderDecoder(), new RecordMetadataDecoder());
    return asMapFromWrapped(record);
  }

  private static Map<String, @Nullable Object> asMapFromWrapped(final RawLogRecord record) {
    decodeMetadata(record);
    return asMap(
        new UnsafeBuffer(record.valueBuffer(), record.valueOffset(), record.valueLength()),
        record.position());
  }

  static Map<String, @Nullable Object> asMap(final DirectBuffer value, final long position) {
    try {
      // The converter does not declare that MsgPack nil can occur at the root or in fields.
      @SuppressWarnings("NullAway")
      final @Nullable Map<String, @Nullable Object> map = MsgPackConverter.convertToMap(value);
      if (map != null) {
        return map;
      }
    } catch (final RuntimeException ignored) {
      // Parser exceptions can include field names or values from the payload.
    }
    throw malformedValue(position, value.capacity());
  }

  private static RecordMetadata decodeMetadata(final RawLogRecord record) {
    try {
      final var buffer =
          new UnsafeBuffer(
              record.metadataBuffer(), record.metadataOffset(), record.metadataLength());
      final var metadata = new RecordMetadata();
      metadata.wrap(buffer, 0, buffer.capacity());
      // Authorization is lazy; validate it even when no CopiedRecord will be constructed.
      metadata.getAuthorization();
      return metadata;
    } catch (final RuntimeException e) {
      throw new MalformedLogEntryException(
          "Failed to decode metadata at position %d".formatted(record.position()), e);
    }
  }

  private static LogRecord decodeFromWrapped(
      final int partitionId,
      final RawLogRecord record,
      final RecordMetadataDecoder metadataDecoder) {
    final var metadata = decodeMetadata(record);
    final var value = new UnsafeBuffer(new byte[record.valueLength()]);
    value.putBytes(0, record.valueBuffer(), record.valueOffset(), record.valueLength());
    final var recordValue = UnifiedRecordValue.fromValueType(metadata.getValueType());
    if (recordValue == null) {
      return toUnknown(
          partitionId, record, metadataDecoder, value, LogRecord.Unknown.Reason.UNKNOWN_VALUE_TYPE);
    }
    if (value.capacity() == 0) {
      throw new MalformedLogEntryException(
          "Expected non-empty record value at position %d".formatted(record.position()));
    }

    // Read directly to report the failure offset without exposing payloads in parser exceptions.
    final var reader = new MsgPackReader().wrap(value, 0, value.capacity());
    try {
      recordValue.reset();
      recordValue.read(reader);
    } catch (final RuntimeException e) {
      if (hasUnknownEnumCause(e)
          && isNewerBrokerVersion(
              metadata.getBrokerVersion(), RecordMetadata.CURRENT_BROKER_VERSION)) {
        validateCompleteMsgPack(value, record.position());
        return toUnknown(
            partitionId,
            record,
            metadataDecoder,
            value,
            LogRecord.Unknown.Reason.UNKNOWN_ENUM_VALUE);
      }
      throw new MalformedLogEntryException(
          "Failed to decode %s value at position %d, byte offset %d of %d"
              .formatted(
                  metadata.getValueType(),
                  record.position(),
                  reader.getOffset(),
                  value.capacity()));
    }
    try {
      return new LogRecord.Known(
          new CopiedRecord<>(
              recordValue,
              metadata,
              record.key(),
              partitionId,
              record.position(),
              record.sourceRecordPosition(),
              record.timestamp()));
    } catch (final RuntimeException e) {
      throw new MalformedLogEntryException(
          "Failed to decode record at position %d".formatted(record.position()), e);
    }
  }

  private static LogRecord.Unknown toUnknown(
      final int partitionId,
      final RawLogRecord record,
      final RecordMetadataDecoder metadataDecoder,
      final DirectBuffer value,
      final LogRecord.Unknown.Reason reason) {
    return new LogRecord.Unknown(
        partitionId,
        record.position(),
        record.sourceRecordPosition(),
        record.key(),
        record.timestamp(),
        metadataDecoder.recordType(),
        metadataDecoder.valueTypeRaw(),
        metadataDecoder.intent(),
        readBrokerVersion(metadataDecoder),
        value,
        reason);
  }

  private static void validateCompleteMsgPack(final DirectBuffer value, final long position) {
    final var reader = new MsgPackReader().wrap(value, 0, value.capacity());
    try {
      reader.skipValue();
    } catch (final RuntimeException e) {
      throw malformedValue(position, value.capacity());
    }
    if (reader.getOffset() != value.capacity()) {
      throw new MalformedLogEntryException(
          "Expected complete MsgPack record value of %d bytes at position %d, but consumed %d bytes"
              .formatted(value.capacity(), position, reader.getOffset()));
    }
  }

  private static MalformedLogEntryException malformedValue(final long position, final int length) {
    return new MalformedLogEntryException(
        "Failed to decode MsgPack record value of %d bytes at position %d"
            .formatted(length, position));
  }

  private static boolean hasUnknownEnumCause(final Throwable throwable) {
    for (Throwable current = throwable; current != null; current = current.getCause()) {
      if (current instanceof UnknownEnumValueException) {
        return true;
      }
    }
    return false;
  }

  static boolean isNewerBrokerVersion(
      final VersionInfo recordVersion, final VersionInfo readerVersion) {
    return !readerVersion.equals(VersionInfo.UNKNOWN)
        && VERSION_ORDER.compare(recordVersion, readerVersion) > 0;
  }

  private static void wrapAndValidate(
      final RawLogRecord record,
      final MessageHeaderDecoder headerDecoder,
      final RecordMetadataDecoder metadataDecoder) {
    Objects.requireNonNull(record, "record");
    wrapMetadataHeader(
        Objects.requireNonNull(record.metadataBuffer(), "metadataBuffer"),
        record.metadataOffset(),
        record.metadataLength(),
        headerDecoder,
        metadataDecoder);
    validateSlice(
        Objects.requireNonNull(record.valueBuffer(), "valueBuffer"),
        record.valueOffset(),
        record.valueLength(),
        "record value");
  }

  private static void wrapMetadataHeader(
      final DirectBuffer metadataBuffer,
      final int metadataOffset,
      final int metadataLength,
      final MessageHeaderDecoder headerDecoder,
      final RecordMetadataDecoder metadataDecoder) {
    validateSlice(metadataBuffer, metadataOffset, metadataLength, "record metadata");
    if (metadataLength < MessageHeaderDecoder.ENCODED_LENGTH) {
      throw new MalformedLogEntryException(
          "Expected record metadata header of %d bytes, but got %d bytes"
              .formatted(MessageHeaderDecoder.ENCODED_LENGTH, metadataLength));
    }
    headerDecoder.wrap(metadataBuffer, metadataOffset);
    if (headerDecoder.schemaId() != RecordMetadataDecoder.SCHEMA_ID
        || headerDecoder.templateId() != RecordMetadataDecoder.TEMPLATE_ID) {
      throw new MalformedLogEntryException(
          "Expected record metadata (schema %d, template %d), but got schema %d, template %d"
              .formatted(
                  RecordMetadataDecoder.SCHEMA_ID,
                  RecordMetadataDecoder.TEMPLATE_ID,
                  headerDecoder.schemaId(),
                  headerDecoder.templateId()));
    }
    final int version = headerDecoder.version();
    if (version < MIN_SUPPORTED_METADATA_VERSION) {
      throw new MalformedLogEntryException(
          "Unsupported record metadata version %d (minimum supported version is %d)"
              .formatted(version, MIN_SUPPORTED_METADATA_VERSION));
    }
    final int blockLength = headerDecoder.blockLength();
    if (blockLength < MIN_SUPPORTED_METADATA_BLOCK_LENGTH) {
      throw new MalformedLogEntryException(
          "Expected record metadata block of at least %d bytes, but got %d bytes"
              .formatted(MIN_SUPPORTED_METADATA_BLOCK_LENGTH, blockLength));
    }
    if (headerDecoder.encodedLength() + blockLength > metadataLength) {
      throw new MalformedLogEntryException(
          "Expected record metadata block of %d bytes to fit %d metadata bytes"
              .formatted(blockLength, metadataLength));
    }
    metadataDecoder.wrap(
        metadataBuffer, metadataOffset + headerDecoder.encodedLength(), blockLength, version);
  }

  private static void validateSlice(
      final DirectBuffer buffer, final int offset, final int length, final String what) {
    final long remaining = (long) buffer.capacity() - offset;
    if (offset < 0 || length < 0 || length > remaining) {
      throw new MalformedLogEntryException(
          "Expected %s of %d bytes at byte %d, but only %d bytes remain"
              .formatted(what, length, offset, Math.max(0L, remaining)));
    }
  }

  private static String readBrokerVersion(final RecordMetadataDecoder decoder) {
    final var version = decoder.brokerVersion();
    return version.majorVersion() + "." + version.minorVersion() + "." + version.patchVersion();
  }

  private static final class FlyweightLogRecordView implements LogRecordView {

    private final int partitionId;
    private final MessageHeaderDecoder headerDecoder = new MessageHeaderDecoder();
    private final RecordMetadataDecoder metadataDecoder = new RecordMetadataDecoder();

    @SuppressWarnings("NullAway.Init")
    private RawLogRecord record;

    FlyweightLogRecordView(final int partitionId) {
      this.partitionId = partitionId;
    }

    void wrap(final RawLogRecord record) {
      wrapAndValidate(record, headerDecoder, metadataDecoder);
      this.record = record;
    }

    @Override
    public int partitionId() {
      return partitionId;
    }

    @Override
    public long position() {
      return record.position();
    }

    @Override
    public long sourceRecordPosition() {
      return record.sourceRecordPosition();
    }

    @Override
    public long key() {
      return record.key();
    }

    @Override
    public long timestamp() {
      return record.timestamp();
    }

    @Override
    public RecordType recordType() {
      return metadataDecoder.recordType();
    }

    @Override
    public ValueType valueType() {
      return metadataDecoder.valueType();
    }

    @Override
    public int rawValueType() {
      return metadataDecoder.valueTypeRaw();
    }

    @Override
    public int rawIntent() {
      return metadataDecoder.intent();
    }

    @Override
    public String brokerVersion() {
      return readBrokerVersion(metadataDecoder);
    }

    @Override
    public boolean isKnownValueType() {
      final var type = valueType();
      return type != ValueType.SBE_UNKNOWN && type != ValueType.NULL_VAL;
    }

    @Override
    public RawLogRecord raw() {
      return record;
    }

    @Override
    public Map<String, @Nullable Object> asMap() {
      return asMapFromWrapped(record);
    }

    @Override
    public LogRecord decode() {
      return decodeFromWrapped(partitionId, record, metadataDecoder);
    }
  }
}
