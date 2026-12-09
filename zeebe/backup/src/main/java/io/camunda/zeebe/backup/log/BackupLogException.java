/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

import org.jspecify.annotations.Nullable;

/**
 * The streaming backup log in the object store cannot be read as requested: a history manifest is
 * missing, corrupt, or mismatched, a segment is corrupt or disagrees with its footer, the log has a
 * gap, a requested position is never reached, or the store keeps failing.
 */
public final class BackupLogException extends RuntimeException {

  private final boolean storeFailure;

  public BackupLogException(final String message) {
    this(message, null, false);
  }

  public BackupLogException(final String message, final Throwable cause) {
    this(message, cause, false);
  }

  private BackupLogException(
      final String message, final @Nullable Throwable cause, final boolean storeFailure) {
    super(message, cause);
    this.storeFailure = storeFailure;
  }

  /** The store kept failing or the read was interrupted, so reading again may succeed. */
  static BackupLogException storeFailure(final String message, final @Nullable Throwable cause) {
    return new BackupLogException(message, cause, true);
  }

  /**
   * Whether the store kept failing or the read was interrupted, so reading again may succeed, as
   * opposed to the log being inconsistent or corrupt.
   */
  public boolean isStoreFailure() {
    return storeFailure;
  }
}
