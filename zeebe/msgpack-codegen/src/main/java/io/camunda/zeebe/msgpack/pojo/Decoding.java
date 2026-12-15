/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.pojo;

import io.camunda.zeebe.msgpack.MsgpackPropertyException;
import io.camunda.zeebe.msgpack.spec.MsgPackCodes;
import io.camunda.zeebe.msgpack.spec.MsgPackFormat;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackType;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.msgpack.value.BaseValue;
import io.camunda.zeebe.msgpack.value.DocumentValue;
import io.camunda.zeebe.msgpack.value.StringValue;
import io.camunda.zeebe.msgpack.value.UnknownEnumValueException;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Base64;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;

/**
 * Helpers called by generated deserializers. Not meant to be used directly.
 *
 * <p>Reading and writing msgpack itself is the job of {@link MsgPackReader} and {@link
 * MsgPackWriter}; what remains here are the semantics of the legacy property types that the
 * generated code replaces, like the default of an unset property or the JSON of a {@code
 * StringValue}.
 */
public final class Decoding {
  public static final DirectBuffer EMPTY = new UnsafeBuffer(new byte[0]);

  private Decoding() {}

  /**
   * Returns the value of a property without a default, for the non-null getter of a
   * {@code @Nullable} field: {@code return Decoding.required(field, "key");}. Fails like the {@code
   * getValue()} of a legacy property that was never set.
   *
   * @throws MsgpackPropertyException if the value is null, which means that it is unset
   */
  public static <T> T required(final @Nullable T value, final String key) {
    if (value == null) {
      throw unset(key);
    }
    return value;
  }

  /** The exception of the {@code getValue()} of a legacy property that is unset. */
  public static MsgpackPropertyException unset(final String key) {
    return new MsgpackPropertyException(
        new StringValue(key), "Expected a value or default value to be specified, but has nothing");
  }

  /**
   * Returns the encoded value of a raw property, to be written as it is.
   *
   * @throws IllegalStateException if the property holds no bytes, which are no msgpack value
   */
  public static DirectBuffer raw(final DirectBuffer value, final String key) {
    if (value.capacity() == 0) {
      throw new IllegalStateException("Property '" + key + "' holds no encoded value");
    }
    return value;
  }

  /**
   * Returns the document to store for {@code value}, like {@code DocumentValue#wrap} does: an empty
   * or nil value is the empty document {@link DocumentValue#EMPTY_DOCUMENT} (shared, never modify
   * it), a map is returned as it is. Call it in a setter of a {@code document} field to keep the
   * guarantee of the {@code DocumentProperty} that only a map can be stored.
   *
   * @throws IllegalArgumentException if the value is not a msgpack map
   */
  public static DirectBuffer document(final DirectBuffer value) {
    final int length = value.capacity();
    if (length == 0 || (length == 1 && value.getByte(0) == MsgPackCodes.NIL)) {
      return DocumentValue.EMPTY_DOCUMENT;
    }
    final MsgPackType type = MsgPackFormat.valueOf(value.getByte(0)).getType();
    if (type != MsgPackType.MAP) {
      throw new IllegalArgumentException(
          "Expected document to be a root level object, but was '%s'".formatted(type.name()));
    }
    return value;
  }

  /**
   * Reads a document, which is stored as a binary, as a new view on the source buffer, see {@link
   * MsgPackReader#readBinary()} and {@link #document}.
   */
  public static UnsafeBuffer readDocument(final MsgPackReader reader) {
    return readDocument(reader, new UnsafeBuffer(0, 0));
  }

  /** Wraps {@code target} around a document of the source buffer, see {@link #readDocument}. */
  public static UnsafeBuffer readDocument(final MsgPackReader reader, final UnsafeBuffer target) {
    reader.readBinary(target);
    final DirectBuffer document = document(target);
    if (document != target) {
      target.wrap(document);
    }
    return target;
  }

  /**
   * Returns a view on a new array holding the bytes of {@code source}, or null for null. Used to
   * copy a string, binary, raw value or document, which are only views on another buffer.
   */
  public static @Nullable UnsafeBuffer copy(final @Nullable DirectBuffer source) {
    return source == null ? null : new UnsafeBuffer(bytesOf(source));
  }

  /** Wraps {@code target} around a new array holding the bytes of {@code source}. */
  public static void copyInto(final DirectBuffer source, final UnsafeBuffer target) {
    target.wrap(bytesOf(source));
  }

  private static byte[] bytesOf(final DirectBuffer source) {
    final byte[] bytes = new byte[source.capacity()];
    source.getBytes(0, bytes);
    return bytes;
  }

  /**
   * Copies a nested value that is not a generated POJO and has no copy of its own: it is written to
   * a new array and read from it. {@code target} is reset first and then references the array,
   * which nothing else uses, so it is independent of {@code source}.
   */
  public static void copyValue(final BaseValue source, final BaseValue target) {
    final int length = source.getEncodedLength();
    final var buffer = new UnsafeBuffer(new byte[length]);
    source.write(new MsgPackWriter().wrap(buffer, 0));
    target.reset();
    target.read(new MsgPackReader().wrap(buffer, 0, length));
  }

  /** Appends a string as JSON like {@code StringValue}: quoted, and not escaped. */
  public static void appendString(final StringBuilder builder, final @Nullable DirectBuffer value) {
    appendJavaString(
        builder, value == null ? null : value.getStringWithoutLengthUtf8(0, value.capacity()));
  }

  public static void appendJavaString(final StringBuilder builder, final @Nullable String value) {
    if (value == null) {
      builder.append("null");
    } else {
      builder.append('"').append(value).append('"');
    }
  }

  /** Appends a binary or document as JSON like {@code BinaryValue}: quoted base64. */
  public static void appendBinary(final StringBuilder builder, final @Nullable DirectBuffer value) {
    if (value == null) {
      builder.append("null");
      return;
    }
    final byte[] bytes = new byte[value.capacity()];
    value.getBytes(0, bytes);
    builder.append('"').append(Base64.getEncoder().encodeToString(bytes)).append('"');
  }

  /** Appends a raw value as JSON like {@code PackedValue}: only its length, quoted. */
  public static void appendRaw(final StringBuilder builder, final @Nullable DirectBuffer value) {
    builder
        .append('"')
        .append("[packed value (length=")
        .append(value == null ? 0 : value.capacity())
        .append(")]\"");
  }

  /** Appends an enum constant as JSON like {@code EnumValue}: quoted name, or null. */
  public static void appendEnum(final StringBuilder builder, final @Nullable Enum<?> value) {
    if (value == null) {
      builder.append("null");
    } else {
      builder.append('"').append(value).append('"');
    }
  }

  /**
   * Reads a string and resolves it to the constant with that {@code name()}, like {@code
   * EnumValue}, without allocating. {@code names} are the names of {@code values}.
   */
  public static <E extends Enum<E>> E readEnum(
      final MsgPackReader reader,
      final Class<E> type,
      final DirectBuffer[] names,
      final E[] values) {
    final int length = reader.readStringLength();
    final int offset = reader.getOffset();
    reader.skipBytes(length);
    final DirectBuffer buffer = reader.getBuffer();
    for (int i = 0; i < names.length; i++) {
      if (BufferUtil.contentsEqual(names[i], buffer, offset, length)) {
        return values[i];
      }
    }
    // LogRecordReader recognizes newer broker enums by the same cause as EnumValue.read.
    final var rawName = buffer.getStringWithoutLengthUtf8(offset, length);
    try {
      return Enum.valueOf(type, rawName);
    } catch (final IllegalArgumentException e) {
      throw new UnknownEnumValueException(type, rawName, e);
    }
  }

  /** Names the property whose value could not be read, like {@code ObjectValue} does. */
  public static RuntimeException propertyFailure(
      final DirectBuffer buffer, final int keyOffset, final int keyLength, final Throwable cause) {
    return new RuntimeException(
        "Could not read property '%s'"
            .formatted(buffer.getStringWithoutLengthUtf8(keyOffset, keyLength)),
        cause);
  }
}
