/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.encoding;

import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** Snapshots a nested record as one complete MessagePack map, without a binary header. */
@NullMarked
public final class EmbeddedRecordValues {
  public static final DirectBuffer EMPTY_MAP = new UnsafeBuffer(new byte[] {(byte) 0x80});

  private EmbeddedRecordValues() {}

  public static DirectBuffer encode(final @Nullable MsgpackRecordValue value) {
    return value == null ? EMPTY_MAP : BufferUtil.createCopy(value);
  }

  public static @Nullable MsgpackRecordValue decode(
      final ValueType type, final DirectBuffer bytes) {
    if (type == ValueType.NULL_VAL) {
      return null;
    }
    if (EMPTY_MAP.equals(bytes)) {
      return new UnifiedRecordValue(0);
    }
    final var value = MsgpackRecordValue.fromValueType(type);
    if (value == null) {
      throw new IllegalStateException("Unknown embedded record type: " + type);
    }
    // The returned record can outlive the parent's input buffer and must be independently mutable.
    value.wrap(BufferUtil.cloneBuffer(bytes));
    return value;
  }
}
