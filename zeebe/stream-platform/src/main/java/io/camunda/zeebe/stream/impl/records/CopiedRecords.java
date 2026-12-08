/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.impl.records;

import io.camunda.zeebe.log.format.RawLogRecord;
import io.camunda.zeebe.log.records.LogRecord;
import io.camunda.zeebe.log.records.LogRecordReader;
import io.camunda.zeebe.logstreams.log.LoggedEvent;
import io.camunda.zeebe.protocol.impl.record.CopiedRecord;
import org.agrona.DirectBuffer;

public final class CopiedRecords {

  private CopiedRecords() {}

  @SuppressWarnings("rawtypes")
  public static CopiedRecord createCopiedRecord(final int partitionId, final LoggedEvent rawEvent) {
    final var decoded = LogRecordReader.decode(partitionId, new LoggedEventRawRecord(rawEvent));
    return switch (decoded) {
      case final LogRecord.Known known -> (CopiedRecord<?>) known.record();
      case final LogRecord.Unknown unknown ->
          throw new IllegalArgumentException(
              "Cannot copy unsupported record at position %d (reason %s, value type %d, broker version %s)"
                  .formatted(
                      unknown.position(),
                      unknown.reason(),
                      unknown.valueType(),
                      unknown.brokerVersion()));
    };
  }

  private record LoggedEventRawRecord(LoggedEvent event) implements RawLogRecord {

    @Override
    public short version() {
      return event.getVersion();
    }

    @Override
    public boolean shouldSkipProcessing() {
      return event.shouldSkipProcessing();
    }

    @Override
    public long position() {
      return event.getPosition();
    }

    @Override
    public long sourceRecordPosition() {
      return event.getSourceEventPosition();
    }

    @Override
    public long key() {
      return event.getKey();
    }

    @Override
    public long timestamp() {
      return event.getTimestamp();
    }

    @Override
    public DirectBuffer metadataBuffer() {
      return event.getMetadata();
    }

    @Override
    public int metadataOffset() {
      return event.getMetadataOffset();
    }

    @Override
    public int metadataLength() {
      return event.getMetadataLength();
    }

    @Override
    public DirectBuffer valueBuffer() {
      return event.getValueBuffer();
    }

    @Override
    public int valueOffset() {
      return event.getValueOffset();
    }

    @Override
    public int valueLength() {
      return event.getValueLength();
    }
  }
}
