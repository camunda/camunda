/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

/**
 * Thrown by {@link BackupStore#saveInProgress(Backup)} when its create-only write finds that a
 * manifest already exists for the backup, so the caller knows that another attempt owns that
 * manifest rather than being unsure whether its own write landed.
 */
public final class ManifestAlreadyExistsException extends RuntimeException {

  public ManifestAlreadyExistsException(final BackupIdentifier id, final Throwable cause) {
    super("Manifest of backup %s already exists".formatted(id), cause);
  }
}
