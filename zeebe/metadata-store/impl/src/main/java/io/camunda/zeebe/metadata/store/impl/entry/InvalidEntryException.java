/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.impl.entry;

/**
 * An entry that a replica cannot apply: it is not in a format this version reads, or it breaks a
 * rule of the format. A replica never skips such an entry, so the message names the cause.
 */
public final class InvalidEntryException extends RuntimeException {

  public InvalidEntryException(final String message) {
    super(message);
  }

  public InvalidEntryException(final String message, final Throwable cause) {
    super(message, cause);
  }
}
