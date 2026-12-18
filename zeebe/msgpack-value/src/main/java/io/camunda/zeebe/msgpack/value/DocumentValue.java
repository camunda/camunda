/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.value;

import io.camunda.zeebe.msgpack.spec.MsgPackCodes;
import io.camunda.zeebe.msgpack.spec.MsgPackFormat;
import io.camunda.zeebe.msgpack.spec.MsgPackHelper;
import io.camunda.zeebe.msgpack.spec.MsgPackType;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

public final class DocumentValue extends BinaryValue {
  public static final DirectBuffer EMPTY_DOCUMENT = new UnsafeBuffer(MsgPackHelper.EMTPY_OBJECT);

  public DocumentValue() {}

  public DocumentValue(final DirectBuffer initialValue, final int offset, final int length) {
    super(initialValue, offset, length);
  }

  /**
   * Returns the map unchanged, or the shared empty document for empty or nil input.
   *
   * @throws IllegalArgumentException if the root is not a map and the input is neither empty nor
   *     nil
   */
  public static DirectBuffer normalize(final DirectBuffer value) {
    return hasMap(value, 0, value.capacity()) ? value : EMPTY_DOCUMENT;
  }

  @Override
  public void wrap(final DirectBuffer buff, final int offset, final int length) {
    if (hasMap(buff, offset, length)) {
      super.wrap(buff, offset, length);
    } else {
      super.wrap(EMPTY_DOCUMENT, 0, EMPTY_DOCUMENT.capacity());
    }
  }

  private static boolean hasMap(final DirectBuffer buffer, final int offset, final int length) {
    if (length == 0 || (length == 1 && buffer.getByte(offset) == MsgPackCodes.NIL)) {
      return false;
    }
    final var type = MsgPackFormat.valueOf(buffer.getByte(offset)).getType();
    if (type != MsgPackType.MAP) {
      throw new IllegalArgumentException(
          "Expected document to be a root level object, but was '%s'".formatted(type.name()));
    }
    return true;
  }
}
