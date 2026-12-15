/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.log;

/**
 * The streaming backup log in the object store cannot be read as requested: a history manifest is
 * missing, corrupt, or mismatched, a segment is corrupt or disagrees with its footer, the log has a
 * gap, a requested position is never reached, or the store keeps failing.
 */
public final class BackupLogException extends RuntimeException {

  public BackupLogException(final String message) {
    super(message);
  }

  public BackupLogException(final String message, final Throwable cause) {
    super(message, cause);
  }
}
