/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.spec;

import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.ARRAY16;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.ARRAY32;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.BIN16;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.BIN32;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.BIN8;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.BYTE_ORDER;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.FALSE;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.FLOAT32;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.FLOAT64;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.INT16;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.INT32;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.INT64;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.INT8;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.MAP16;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.MAP32;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.STR16;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.STR32;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.STR8;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.TRUE;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.UINT16;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.UINT32;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.UINT64;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.UINT8;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.isFixInt;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.isFixStr;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.isFixedArray;
import static io.camunda.zeebe.msgpack.spec.MsgPackCodes.isFixedMap;
import static org.agrona.BitUtil.SIZE_OF_INT;
import static org.agrona.BitUtil.SIZE_OF_SHORT;

import java.nio.charset.StandardCharsets;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

public final class MsgPackReader {
  private final MsgPackToken token = new MsgPackToken();
  private final DirectBuffer buffer = new UnsafeBuffer(0, 0);
  private int offset;

  public MsgPackReader wrap(final DirectBuffer buffer, final int offset, final int length) {
    this.buffer.wrap(buffer, offset, length);
    this.offset = 0;
    return this;
  }

  public void reset() {
    offset = 0;
  }

  public int readMapHeader() {
    final byte headerByte = buffer.getByte(offset);
    ++offset;

    final int mapSize;

    if (isFixedMap(headerByte)) {
      mapSize = headerByte & (byte) 0x0F;
    } else {
      switch (headerByte) {
        case MAP16:
          mapSize = buffer.getShort(offset, BYTE_ORDER) & 0xffff;
          offset += SIZE_OF_SHORT;
          break;

        case MAP32:
          mapSize = (int) ensurePositive(buffer.getInt(offset, BYTE_ORDER));
          offset += SIZE_OF_INT;
          break;

        default:
          throw exceptionOnUnknownHeader("map", headerByte);
      }
    }

    return mapSize;
  }

  public int readArrayHeader() {
    final byte headerByte = buffer.getByte(offset);
    ++offset;

    final int mapSize;

    if (isFixedArray(headerByte)) {
      mapSize = headerByte & (byte) 0x0F;
    } else {
      switch (headerByte) {
        case ARRAY16:
          mapSize = buffer.getShort(offset, BYTE_ORDER) & 0xffff;
          offset += SIZE_OF_SHORT;
          break;

        case ARRAY32:
          mapSize = (int) ensurePositive(buffer.getInt(offset, BYTE_ORDER));
          offset += SIZE_OF_INT;
          break;

        default:
          throw exceptionOnUnknownHeader("array", headerByte);
      }
    }

    return mapSize;
  }

  public int readStringLength() {
    final byte headerByte = buffer.getByte(offset);
    ++offset;

    final int stringLength;

    if (isFixStr(headerByte)) {
      stringLength = headerByte & (byte) 0x1F;
    } else {
      switch (headerByte) {
        case STR8:
          stringLength = buffer.getByte(offset) & 0xff;
          ++offset;
          break;

        case STR16:
          stringLength = buffer.getShort(offset, BYTE_ORDER) & 0xffff;
          offset += SIZE_OF_SHORT;
          break;

        case STR32:
          stringLength = (int) ensurePositive(buffer.getInt(offset, BYTE_ORDER));
          offset += SIZE_OF_INT;
          break;

        default:
          throw exceptionOnUnknownHeader("string", headerByte);
      }
    }
    return stringLength;
  }

  /**
   * Reads a string as a new view on the buffer, see {@link #readString(UnsafeBuffer)}. Allocates
   * the view; the overload that takes a target does not.
   */
  public UnsafeBuffer readString() {
    return readString(new UnsafeBuffer(0, 0));
  }

  /**
   * Reads a string and wraps {@code target} around it. Nothing is copied, so the result is only
   * valid while the buffer is not reused.
   *
   * @throws MsgpackReaderException if the string is truncated
   */
  public UnsafeBuffer readString(final UnsafeBuffer target) {
    return slice(readStringLength(), target);
  }

  /**
   * Reads a string and decodes it as UTF-8, so the result does not depend on the lifetime of the
   * buffer.
   *
   * @throws MsgpackReaderException if the string is truncated, or if it is not valid UTF-8
   */
  public String readStringUtf8() {
    final int length = readStringLength();
    final int start = offset;
    skipBytes(length);
    final byte[] bytes = buffer.byteArray();
    final String text =
        bytes == null
            ? buffer.getStringWithoutLengthUtf8(start, length)
            : new String(bytes, buffer.wrapAdjustment() + start, length, StandardCharsets.UTF_8);
    // The JDK replaces malformed UTF-8 with U+FFFD. Only check for a lossy round trip when
    // that character occurs, since it can also be part of the original text.
    if (text.indexOf('\uFFFD') >= 0 && !isUtf8(text, start, length)) {
      throw new MsgpackReaderException("Invalid UTF-8 in string");
    }
    return text;
  }

  private boolean isUtf8(final String text, final int start, final int length) {
    final byte[] encoded = text.getBytes(StandardCharsets.UTF_8);
    if (encoded.length != length) {
      return false;
    }
    for (int i = 0; i < length; i++) {
      if (encoded[i] != buffer.getByte(start + i)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Reads a binary as a new view on the buffer, see {@link #readBinary(UnsafeBuffer)}. Allocates
   * the view; the overload that takes a target does not.
   */
  public UnsafeBuffer readBinary() {
    return readBinary(new UnsafeBuffer(0, 0));
  }

  /**
   * Reads a binary and wraps {@code target} around it, see {@link #readString(UnsafeBuffer)}.
   *
   * @throws MsgpackReaderException if the binary is truncated
   */
  public UnsafeBuffer readBinary(final UnsafeBuffer target) {
    return slice(readBinaryLength(), target);
  }

  private UnsafeBuffer slice(final int length, final UnsafeBuffer target) {
    final int start = offset;
    skipBytes(length);
    target.wrap(buffer, start, length);
    return target;
  }

  public int readBinaryLength() {
    final int length;

    final byte headerByte = buffer.getByte(offset);
    ++offset;

    switch (headerByte) {
      case BIN8:
        length = buffer.getByte(offset) & 0xff;
        ++offset;
        break;

      case BIN16:
        length = buffer.getShort(offset, BYTE_ORDER) & 0xffff;
        offset += SIZE_OF_SHORT;
        break;

      case BIN32:
        length = (int) ensurePositive(buffer.getInt(offset, BYTE_ORDER));
        offset += SIZE_OF_INT;
        break;

      default:
        throw exceptionOnUnknownHeader("binary", headerByte);
    }

    return length;
  }

  /**
   * Integer is the term of the msgpack spec for all natural numbers
   *
   * @return the value
   */
  public long readInteger() {
    final byte headerByte = buffer.getByte(offset);
    ++offset;

    final long val;

    if (isFixInt(headerByte)) {
      val = headerByte;
    } else {
      switch (headerByte) {
        case UINT8:
          val = buffer.getByte(offset) & 0xffL;
          ++offset;
          break;

        case UINT16:
          val = buffer.getShort(offset, BYTE_ORDER) & 0xffffL;
          offset += 2;
          break;

        case UINT32:
          val = buffer.getInt(offset, BYTE_ORDER) & 0xffff_ffffL;
          offset += 4;
          break;

        case UINT64:
          val = ensurePositive(buffer.getLong(offset, BYTE_ORDER));
          offset += 8;
          break;

        case INT8:
          val = buffer.getByte(offset);
          ++offset;
          break;

        case INT16:
          val = buffer.getShort(offset, BYTE_ORDER);
          offset += 2;
          break;

        case INT32:
          val = buffer.getInt(offset, BYTE_ORDER);
          offset += 4;
          break;

        case INT64:
          val = buffer.getLong(offset, BYTE_ORDER);
          offset += 8;
          break;

        default:
          throw exceptionOnUnknownHeader("long", headerByte);
      }
    }

    return val;
  }

  /**
   * Reads an integer that fits in an {@code int}.
   *
   * @throws MsgpackReaderException if the value is outside the {@code int} range
   */
  public int readInt() {
    final long value = readInteger();
    if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
      throw new MsgpackReaderException(
          String.format("Expected an int value, but got %d, which is out of range", value));
    }
    return (int) value;
  }

  /**
   * Float is the term in the msgpack spec for all values represented by Java types float and double
   *
   * @return the value
   */
  public double readFloat() {
    final byte headerByte = buffer.getByte(offset);
    ++offset;
    final double value;

    switch (headerByte) {
      case FLOAT32:
        value = buffer.getFloat(offset, BYTE_ORDER);
        offset += 4;
        break;
      case FLOAT64:
        value = buffer.getDouble(offset, BYTE_ORDER);
        offset += 8;
        break;
      default:
        throw exceptionOnUnknownHeader("float", headerByte);
    }

    return value;
  }

  public boolean readBoolean() {
    final byte headerByte = buffer.getByte(offset);
    ++offset;

    return switch (headerByte) {
      case TRUE -> true;
      case FALSE -> false;
      default -> throw exceptionOnUnknownHeader("boolean", headerByte);
    };
  }

  public MsgPackToken readToken() {
    final byte b = buffer.getByte(offset);
    final MsgPackFormat format = MsgPackFormat.valueOf(b);

    switch (format.type) {
      case INTEGER:
        token.setType(MsgPackType.INTEGER);
        token.setValue(readInteger());
        break;
      case FLOAT:
        token.setType(MsgPackType.FLOAT);
        token.setValue(readFloat());
        break;
      case BOOLEAN:
        token.setType(MsgPackType.BOOLEAN);
        token.setValue(readBoolean());
        break;
      case MAP:
        token.setType(MsgPackType.MAP);
        token.setMapHeader(readMapHeader());
        break;
      case ARRAY:
        token.setType(MsgPackType.ARRAY);
        token.setArrayHeader(readArrayHeader());
        break;
      case NIL:
        token.setType(MsgPackType.NIL);
        skipValue();
        break;
      case BINARY:
        token.setType(MsgPackType.BINARY);
        final int binaryLength = readBinaryLength();
        // check the bounds before taking the view, which would fail with an
        // IndexOutOfBoundsException instead of a MsgpackReaderException
        final int binaryOffset = offset;
        skipBytes(binaryLength);
        token.setValue(buffer, binaryOffset, binaryLength);
        break;
      case STRING:
        token.setType(MsgPackType.STRING);
        final int stringLength = readStringLength();
        final int stringOffset = offset;
        skipBytes(stringLength);
        token.setValue(buffer, stringOffset, stringLength);
        break;
      case EXTENSION:
      case NEVER_USED:
      default:
        throw new MsgpackReaderException(
            String.format("Unknown token format '%s'", format.getType().name()));
    }

    return token;
  }

  public DirectBuffer getBuffer() {
    return buffer;
  }

  public int getOffset() {
    return offset;
  }

  /**
   * Skips one complete value.
   *
   * @throws MsgpackReaderException if the value ends past the end of the buffer, which means that
   *     its payload is truncated
   * @throws IndexOutOfBoundsException if a header byte or length of the value is missing, since
   *     reading them fails before the bounds can be checked
   */
  public void skipValue() {
    skipValues(1);
  }

  /**
   * Skips {@code count} complete values.
   *
   * @throws MsgpackReaderException if the values end past the end of the buffer, which means that
   *     their payloads are truncated
   * @throws IndexOutOfBoundsException if a header byte or length of a value is missing, since
   *     reading it fails before the bounds can be checked
   */
  public void skipValues(long count) {
    while (count > 0) {
      final byte b = buffer.getByte(offset);
      ++offset;

      final MsgPackFormat f = MsgPackFormat.valueOf(b);

      switch (f) {
        case POSFIXINT:
        case NEGFIXINT:
        case BOOLEAN:
        case NIL:
          break;
        case FIXMAP:
          {
            final int mapLen = b & 0x0f;
            count += mapLen * 2L;
            break;
          }
        case FIXARRAY:
          {
            final int arrayLen = b & 0x0f;
            count += arrayLen;
            break;
          }
        case FIXSTR:
          {
            final int strLen = b & 0x1f;
            offset += strLen;
            break;
          }
        case INT8:
        case UINT8:
          ++offset;
          break;
        case INT16:
        case UINT16:
          offset += 2;
          break;
        case INT32:
        case UINT32:
        case FLOAT32:
          offset += 4;
          break;
        case INT64:
        case UINT64:
        case FLOAT64:
          offset += 8;
          break;
        case BIN8:
        case STR8:
          offset += 1 + Byte.toUnsignedInt(buffer.getByte(offset));
          break;
        case BIN16:
        case STR16:
          offset += 2 + Short.toUnsignedInt(buffer.getShort(offset, BYTE_ORDER));
          break;
        case BIN32:
        case STR32:
          offset += 4 + (int) ensurePositive(buffer.getInt(offset, BYTE_ORDER));
          break;
        case FIXEXT1:
          offset += 2;
          break;
        case FIXEXT2:
          offset += 3;
          break;
        case FIXEXT4:
          offset += 5;
          break;
        case FIXEXT8:
          offset += 9;
          break;
        case FIXEXT16:
          offset += 17;
          break;
        case EXT8:
          offset += 1 + 1 + Byte.toUnsignedInt(buffer.getByte(offset));
          break;
        case EXT16:
          offset += 1 + 2 + Short.toUnsignedInt(buffer.getShort(offset, BYTE_ORDER));
          break;
        case EXT32:
          offset += 1 + 4 + (int) ensurePositive(buffer.getInt(offset, BYTE_ORDER));
          break;
        case ARRAY16:
          count += Short.toUnsignedInt(buffer.getShort(offset, BYTE_ORDER));
          offset += 2;
          break;
        case ARRAY32:
          count += ensurePositive(buffer.getInt(offset, BYTE_ORDER));
          offset += 4;
          break;
        case MAP16:
          count += Short.toUnsignedInt(buffer.getShort(offset, BYTE_ORDER)) * 2L;
          offset += 2;
          break;
        case MAP32:
          count += ensurePositive(buffer.getInt(offset, BYTE_ORDER)) * 2L;
          offset += 4;
          break;
        case NEVER_USED:
        default:
          throw new MsgpackReaderException("Encountered 0xC1 \"NEVER_USED\" byte");
      }

      requireInBounds();
      count--;
    }
  }

  /**
   * Skips the payload of a string or binary whose length was just read.
   *
   * @throws MsgpackReaderException if the payload ends past the end of the buffer, which means that
   *     it is truncated
   */
  public void skipBytes(final int stringLength) {
    offset += stringLength;
    requireInBounds();
  }

  /**
   * Reads one complete value as a new view on the buffer, see {@link #readRaw(UnsafeBuffer)}.
   * Allocates the view; the overload that takes a target does not.
   */
  public UnsafeBuffer readRaw() {
    return readRaw(new UnsafeBuffer(0, 0));
  }

  /**
   * Reads one complete value and wraps {@code target} around it, see {@link
   * #readString(UnsafeBuffer)}.
   *
   * @throws MsgpackReaderException if the value is truncated
   */
  public UnsafeBuffer readRaw(final UnsafeBuffer target) {
    final int start = offset;
    skipValue();
    target.wrap(buffer, start, offset - start);
    return target;
  }

  public boolean hasNext() {
    return offset < buffer.capacity();
  }

  private void requireInBounds() {
    if (Integer.compareUnsigned(offset, buffer.capacity()) > 0) {
      throw new MsgpackReaderException(
          String.format(
              "Expected a value that ends at offset %d, but the input has only %d bytes",
              offset, buffer.capacity()));
    }
  }

  private MsgpackReaderException exceptionOnUnknownHeader(
      final String name, final byte headerByte) {
    return new MsgpackReaderException(
        String.format(
            "Unable to determine %s type, found unknown header byte 0x%02x at reader offset %d",
            name, headerByte, offset - 1));
  }

  private long ensurePositive(final long size) {
    try {
      return MsgPackHelper.ensurePositive(size);
    } catch (final MsgpackException e) {
      throw new MsgpackReaderException(e);
    }
  }
}
