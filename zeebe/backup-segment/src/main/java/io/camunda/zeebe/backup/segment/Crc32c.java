/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.util.zip.CRC32C;

/** Computes unsigned 32-bit CRC32C checksums for metadata blocks and footers. */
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
}
