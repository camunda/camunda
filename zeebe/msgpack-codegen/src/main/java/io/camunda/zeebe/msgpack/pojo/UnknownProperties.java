/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo;

import io.camunda.zeebe.msgpack.pojo.annotation.MsgpackObject;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.msgpack.value.PackedValue;
import java.util.ArrayList;
import java.util.List;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

/** The encoded key/value entries of properties a {@link MsgpackObject} does not declare. */
public final class UnknownProperties {
  private final List<UnsafeBuffer> entries = new ArrayList<>(0);
  private int count;
  private int length;

  /**
   * Borrows the encoded key and value until the input bytes are reused, like other buffer fields.
   */
  public void readEntry(final MsgPackReader reader, final int entryStart) {
    reader.skipValue();
    final int entryLength = reader.getOffset() - entryStart;
    nextEntry().wrap(reader.getBuffer(), entryStart, entryLength);
    length += entryLength;
  }

  private UnsafeBuffer nextEntry() {
    if (count == entries.size()) {
      entries.add(new UnsafeBuffer(0, 0));
    }
    return entries.get(count++);
  }

  public void write(final MsgPackWriter writer) {
    for (int i = 0; i < count; i++) {
      writer.writeRaw(entries.get(i));
    }
  }

  /** Appends one already encoded key/value entry. The bytes are copied. */
  public void append(final DirectBuffer source, final int offset, final int entryLength) {
    final var bytes = new byte[entryLength];
    source.getBytes(offset, bytes);
    nextEntry().wrap(bytes);
    length += entryLength;
  }

  /** Replaces the entries by a copy of the ones of {@code other}. */
  public void copyFrom(final UnknownProperties other) {
    if (other == this) {
      return;
    }
    clear();
    for (int i = 0; i < other.count; i++) {
      final var entry = other.entries.get(i);
      append(entry, 0, entry.capacity());
    }
  }

  @Override
  public boolean equals(final Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof final UnknownProperties other)
        || count != other.count
        || length != other.length) {
      return false;
    }
    for (int i = 0; i < count; i++) {
      if (!entries.get(i).equals(other.entries.get(i))) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int hashCode() {
    int hash = count;
    for (int i = 0; i < count; i++) {
      final var entry = entries.get(i);
      for (int j = 0; j < entry.capacity(); j++) {
        hash = 31 * hash + entry.getByte(j);
      }
    }
    return hash;
  }

  /**
   * Appends every entry as {@code "key":"[packed value (length=n)]"}, the form in which an {@code
   * UnpackedObject} prints properties it does not declare, with a comma before each entry that does
   * not come first in the object.
   *
   * @param start the length of the builder after the opening brace of the object
   */
  public void appendJson(final StringBuilder builder, final int start) {
    if (isEmpty()) {
      return;
    }
    final var reader = new MsgPackReader();
    for (int i = 0; i < count; i++) {
      final var entry = entries.get(i);
      reader.wrap(entry, 0, entry.capacity());
      if (builder.length() > start) {
        builder.append(',');
      }
      final int keyLength = reader.readStringLength();
      final String key = entry.getStringWithoutLengthUtf8(reader.getOffset(), keyLength);
      reader.skipBytes(keyLength);
      final int valueStart = reader.getOffset();
      reader.skipValue();
      builder.append('"').append(key).append("\":");
      PackedValue.writeJSON(builder, reader.getOffset() - valueStart);
    }
  }

  public int count() {
    return count;
  }

  /** The number of bytes of the encoded entries. */
  public int length() {
    return length;
  }

  public void clear() {
    for (int i = 0; i < count; i++) {
      entries.get(i).wrap(0, 0);
    }
    count = 0;
    length = 0;
  }

  public boolean isEmpty() {
    return count == 0;
  }
}
