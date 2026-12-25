/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo;

import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * A required buffer whose view is reused across reads. An empty value is distinct from an unset
 * field. Declare the holder {@code final}; the field annotations select the encoding.
 */
public final class RequiredBuffer {
  private final UnsafeBuffer value = new UnsafeBuffer(0, 0);
  private boolean isSet;

  public void set(final DirectBuffer source) {
    set(source, 0, source.capacity());
  }

  /** Takes a view of the slice without copying its bytes. */
  public void set(final DirectBuffer source, final int offset, final int length) {
    value.wrap(source, offset, length);
    isSet = true;
  }

  /** Returns a borrowed view, valid only until the holder or its source bytes are reused. */
  public DirectBuffer get() {
    if (!isSet) {
      throw new IllegalStateException(
          "Expected a value or default value to be specified, but has nothing");
    }
    return value;
  }

  public boolean isSet() {
    return isSet;
  }

  public void reset() {
    value.wrap(0, 0);
    isSet = false;
  }

  public void copyFrom(final RequiredBuffer source) {
    if (source.isSet) {
      Decoding.copyInto(source.value, value);
      isSet = true;
    } else {
      reset();
    }
  }

  public void readString(final MsgPackReader reader) {
    reader.readString(value);
    isSet = true;
  }

  public void readBinary(final MsgPackReader reader) {
    reader.readBinary(value);
    isSet = true;
  }

  public void readRaw(final MsgPackReader reader) {
    reader.readRaw(value);
    isSet = true;
  }

  public void readRawMap(final MsgPackReader reader) {
    Decoding.readRawMap(reader, value);
    isSet = true;
  }

  public void readDocument(final MsgPackReader reader) {
    Decoding.readDocument(reader, value);
    isSet = true;
  }
}
