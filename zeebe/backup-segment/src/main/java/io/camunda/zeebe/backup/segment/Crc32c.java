/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.util.zip.CRC32C;
import org.agrona.DirectBuffer;

/** Computes unsigned 32-bit CRC32C checksums for entries, metadata blocks, and footers. */
final class Crc32c {

  private Crc32c() {}

  static long of(final byte[] bytes) {
    return of(bytes, 0, bytes.length);
  }

  static long of(final byte[] bytes, final int offset, final int length) {
    final var crc = new CRC32C();
    crc.update(bytes, offset, length);
    return crc.getValue();
  }

  /**
   * Computes the checksum of all bytes of {@code buffer} with a reused {@code crc}, reading on-heap
   * buffers in place and copying off-heap buffers through {@code chunk}.
   */
  static long of(final CRC32C crc, final DirectBuffer buffer, final byte[] chunk) {
    crc.reset();
    final int length = buffer.capacity();
    final byte[] array = buffer.byteArray();
    if (array != null) {
      crc.update(array, buffer.wrapAdjustment(), length);
      return crc.getValue();
    }
    for (int offset = 0; offset < length; offset += chunk.length) {
      final int chunkLength = Math.min(chunk.length, length - offset);
      buffer.getBytes(offset, chunk, 0, chunkLength);
      crc.update(chunk, 0, chunkLength);
    }
    return crc.getValue();
  }
}
