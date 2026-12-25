/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util.buffer;

import static io.camunda.zeebe.util.StringUtil.getBytes;
import static io.camunda.zeebe.util.buffer.BufferUtil.cloneBuffer;
import static org.assertj.core.api.Assertions.assertThat;

import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.ExpandableDirectByteBuffer;
import org.agrona.MutableDirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

public final class BufferUtilTest {
  protected static final byte[] BYTES1 = getBytes("foo");
  protected static final byte[] BYTES2 = getBytes("bar");
  protected static final byte[] BYTES3 = new byte[BYTES1.length + BYTES2.length];

  static {
    System.arraycopy(BYTES1, 0, BYTES3, 0, BYTES1.length);
    System.arraycopy(BYTES2, 0, BYTES3, BYTES1.length, BYTES2.length);
  }

  @Test
  public void testEquals() {
    assertThat(BufferUtil.contentsEqual(asBuffer(BYTES1), asBuffer(BYTES1))).isTrue();
    assertThat(BufferUtil.contentsEqual(asBuffer(BYTES1), asBuffer(BYTES2))).isFalse();
    assertThat(BufferUtil.contentsEqual(asBuffer(BYTES1), asBuffer(BYTES3))).isFalse();
    assertThat(BufferUtil.contentsEqual(asBuffer(BYTES3), asBuffer(BYTES1))).isFalse();
  }

  @Test
  public void testCloneUnsafeBuffer() {
    // given
    final DirectBuffer src = new UnsafeBuffer(BYTES1);

    // when
    final DirectBuffer dst = cloneBuffer(src);

    // then
    assertThat(dst).isNotSameAs(src).isEqualTo(src).hasSameClassAs(src);
  }

  @Test
  public void testCloneExpandableArrayBuffer() {
    // given
    final MutableDirectBuffer src = new ExpandableArrayBuffer(BYTES1.length);
    src.putBytes(0, BYTES1);

    // when
    final DirectBuffer dst = cloneBuffer(src);

    // then
    assertThat(dst).isNotSameAs(src).isEqualTo(src).hasSameClassAs(src);
  }

  @Test
  public void shouldReturnCopyOfByteArrayWhenWrappingPartialArray() {
    // given
    final byte[] expected = new byte[BYTES1.length - 1];
    final DirectBuffer buffer = new UnsafeBuffer();
    buffer.wrap(BYTES1, 1, BYTES1.length - 1);

    // when
    final byte[] bytes = BufferUtil.bufferAsArray(buffer);
    System.arraycopy(BYTES1, 1, expected, 0, expected.length);

    // then
    assertThat(buffer.byteArray()).isEqualTo(BYTES1);
    assertThat(bytes).isEqualTo(expected);
    assertThat(bytes).isNotEqualTo(BYTES1);
  }

  @Test
  public void shouldReturnNewByteArrayWhenNotWrappingByteArray() {
    // given
    final MutableDirectBuffer buffer = new ExpandableDirectByteBuffer();
    buffer.putBytes(0, BYTES1);

    // when
    final byte[] bytes = BufferUtil.bufferAsArray(buffer);

    // then
    assertThat(buffer.byteArray()).isNull();
    for (int i = 0; i < BYTES1.length; i++) {
      assertThat(bytes[i]).isEqualTo(buffer.getByte(i));
    }
  }

  /**
   * Returning the wrapped array is an inconsistency in the API, because we cannot safely modify the
   * returned array.
   */
  @Test
  public void shouldNotReturnWrappedArrayIfBufferOffsetIsZero() {
    // given
    final DirectBuffer buffer = new UnsafeBuffer(BYTES1);

    // when
    final byte[] bytes = BufferUtil.bufferAsArray(buffer);

    // then
    assertThat(buffer.byteArray()).isEqualTo(BYTES1);
    assertThat(bytes).isNotSameAs(BYTES1);
  }

  @Test
  void shouldKeepEmptyStringBuffersIndependentWhenRewrapped() {
    // given
    final var first = BufferUtil.wrapString("");
    final var second = BufferUtil.wrapString("");

    // when
    first.wrap(BYTES1);

    // then
    assertThat(second.capacity()).isZero();
    assertThat(BufferUtil.bufferAsString(second)).isSameAs("");
  }

  @Test
  public void shouldTreatTwoNullsAsEqualAndNullAsUnequalToABuffer() {
    // then two nulls are the same absent value
    assertThat(BufferUtil.contentsEqual(null, null)).isTrue();

    // and a null is unequal to any buffer, also to an empty one
    assertThat(BufferUtil.contentsEqual(null, asBuffer(BYTES1))).isFalse();
    assertThat(BufferUtil.contentsEqual(asBuffer(BYTES1), null)).isFalse();
    assertThat(BufferUtil.contentsEqual(null, asBuffer(new byte[0]))).isFalse();
  }

  @Test
  public void shouldCompareARangeOfABufferWithTheContentsOfAnother() {
    // given a buffer that holds BYTES3, which starts with BYTES1
    final DirectBuffer buffer = asBuffer(BYTES3);

    // then the range is compared, not the whole buffer
    assertThat(BufferUtil.contentsEqual(asBuffer(BYTES1), buffer, 0, BYTES1.length)).isTrue();
    assertThat(BufferUtil.contentsEqual(asBuffer(BYTES2), buffer, BYTES1.length, BYTES2.length))
        .isTrue();

    // and the expected buffer must have exactly the given length
    assertThat(BufferUtil.contentsEqual(asBuffer(BYTES3), buffer, 0, BYTES1.length)).isFalse();
    assertThat(BufferUtil.contentsEqual(asBuffer(BYTES1), buffer, 1, BYTES1.length)).isFalse();
  }

  @Test
  public void shouldHashNullAsZeroAndAnEmptyBufferAsOne() {
    // then
    assertThat(BufferUtil.contentsHash(null)).isZero();
    assertThat(BufferUtil.contentsHash(asBuffer(new byte[0]))).isEqualTo(1);
  }

  @Test
  public void shouldHashTheBytesOfABufferLikeArraysHashCode() {
    // given
    final byte[] bytes = {1, -2, 3, 127, -128};

    // when
    final int hash = BufferUtil.contentsHash(asBuffer(bytes));

    // then the sign of a byte counts and so does its position
    assertThat(hash).isEqualTo(java.util.Arrays.hashCode(bytes));
    assertThat(hash)
        .isNotEqualTo(BufferUtil.contentsHash(asBuffer(new byte[] {-2, 1, 3, 127, -128})));
  }

  @Test
  public void shouldHashEqualContentsAlike() {
    // given two buffers with the same bytes but different classes
    final byte[] bytes = getBytes("foo");
    final MutableDirectBuffer expandable = new ExpandableArrayBuffer(bytes.length);
    expandable.putBytes(0, bytes);

    // then
    assertThat(BufferUtil.contentsHash(asBuffer(bytes)))
        .isEqualTo(BufferUtil.contentsHash(expandable));
  }

  public DirectBuffer asBuffer(final byte[] bytes) {
    return new UnsafeBuffer(bytes);
  }
}
