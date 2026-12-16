/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

import java.io.IOException;
import java.util.Objects;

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
   * The {@code .seg} object is truncated, malformed, or failed a zstd, metadata, or footer checksum
   * check.
   */
  public static final class Corrupt extends BackupSegmentException {

    public Corrupt(final String message) {
      super(message);
    }

    public Corrupt(final String message, final Throwable cause) {
      super(message, cause);
    }
  }

  /** The {@code .seg} object carries a tail or body format version this reader does not support. */
  public static final class UnsupportedVersion extends BackupSegmentException {

    /** Which layer of the {@code .seg} object carried the unsupported version. */
    public enum Scope {
      /** Trailer/container {@code formatVersion} covering footer and metadata layout. */
      FORMAT,
      /** Body {@code bodyFormatVersion} covering compressed frame and entry encoding. */
      BODY
    }

    private final Scope scope;
    private final int foundVersion;
    private final int supportedVersion;

    public UnsupportedVersion(final int foundVersion) {
      this(Scope.FORMAT, foundVersion, BackupSegmentFooter.FORMAT_VERSION);
    }

    public UnsupportedVersion(
        final Scope scope, final int foundVersion, final int supportedVersion) {
      super(
          switch (Objects.requireNonNull(scope, "scope")) {
            case FORMAT ->
                "Unsupported .seg format version %d (supported: %d)"
                    .formatted(foundVersion, supportedVersion);
            case BODY ->
                "Unsupported .seg body format version %d (supported: %d)"
                    .formatted(foundVersion, supportedVersion);
          });
      this.scope = scope;
      this.foundVersion = foundVersion;
      this.supportedVersion = supportedVersion;
    }

    public Scope scope() {
      return scope;
    }

    public int foundVersion() {
      return foundVersion;
    }

    public int supportedVersion() {
      return supportedVersion;
    }
  }
}
