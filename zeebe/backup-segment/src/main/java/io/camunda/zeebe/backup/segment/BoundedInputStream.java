/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.io.IOException;
import java.io.InputStream;

/** Non-closing byte limiter tracking the exact number of bytes consumed from a caller's stream. */
final class BoundedInputStream extends InputStream {

  private final InputStream in;
  private final long limit;
  private long consumed;

  BoundedInputStream(final InputStream in, final long limit) {
    this.in = in;
    this.limit = limit;
  }

  long consumed() {
    return consumed;
  }

  @Override
  public int read() throws IOException {
    final var one = new byte[1];
    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
  }

  @Override
  public int read(final byte[] b, final int off, final int len) throws IOException {
    if (consumed >= limit) {
      return -1;
    }
    final int toRead = (int) Math.min(len, limit - consumed);
    final int read = in.read(b, off, toRead);
    if (read > 0) {
      consumed += read;
    }
    return read;
  }

  @Override
  public void close() {
    // Caller owns the underlying InputStream.
  }
}
