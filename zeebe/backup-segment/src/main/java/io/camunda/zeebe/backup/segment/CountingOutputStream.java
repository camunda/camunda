/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.io.IOException;
import java.io.OutputStream;

/**
 * Non-closing wrapper that counts total compressed bytes written to a caller-owned stream and can
 * be {@link #discard() discarded} on abort so zstd native cleanup writes nothing further to the
 * sink.
 */
final class CountingOutputStream extends OutputStream {

  private final OutputStream delegate;
  private long bytesWritten;
  private boolean discarded;

  CountingOutputStream(final OutputStream delegate) {
    this.delegate = delegate;
  }

  long bytesWritten() {
    return bytesWritten;
  }

  /** Ignores all subsequent writes and flushes so abort cleanup cannot touch the caller's sink. */
  void discard() {
    discarded = true;
  }

  @Override
  public void write(final int b) throws IOException {
    if (discarded) {
      return;
    }
    delegate.write(b);
    bytesWritten++;
  }

  @Override
  public void write(final byte[] b, final int off, final int len) throws IOException {
    if (discarded) {
      return;
    }
    delegate.write(b, off, len);
    bytesWritten += len;
  }

  @Override
  public void flush() throws IOException {
    if (discarded) {
      return;
    }
    delegate.flush();
  }

  @Override
  public void close() {
    // Caller owns the underlying OutputStream.
  }
}
