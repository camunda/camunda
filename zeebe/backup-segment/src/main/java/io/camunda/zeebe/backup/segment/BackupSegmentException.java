/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.io.IOException;

/**
 * Failure reading or validating a {@code .seg} backup object, distinct from transport {@link
 * IOException}s.
 */
public abstract sealed class BackupSegmentException extends IOException
    permits BackupSegmentException.Corrupt, BackupSegmentException.UnsupportedVersion {

  protected BackupSegmentException(final String message) {
    super(message);
  }

  protected BackupSegmentException(final String message, final Throwable cause) {
    super(message, cause);
  }

  /**
   * The {@code .seg} object is truncated, malformed, or failed a zstd, metadata, footer, or journal
   * entry checksum check.
   */
  public static final class Corrupt extends BackupSegmentException {

    public Corrupt(final String message) {
      super(message);
    }

    public Corrupt(final String message, final Throwable cause) {
      super(message, cause);
    }
  }

  /** The {@code .seg} object carries a format version newer than this reader supports. */
  public static final class UnsupportedVersion extends BackupSegmentException {

    private final int foundVersion;

    public UnsupportedVersion(final int foundVersion) {
      super(
          "Unsupported .seg format version %d (supported: %d)"
              .formatted(foundVersion, BackupSegmentFooter.FORMAT_VERSION));
      this.foundVersion = foundVersion;
    }

    public int foundVersion() {
      return foundVersion;
    }
  }
}
