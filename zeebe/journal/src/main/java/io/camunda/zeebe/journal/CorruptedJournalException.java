/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal;

import io.camunda.zeebe.util.exception.UnrecoverableException;

/**
 * Represents a failure to read or write to the journal which resulted in an inconsistency. This is
 * an unrecoverable error which most likely requires manual intervention to fix (if possible).
 */
public sealed class CorruptedJournalException extends UnrecoverableException {

  public CorruptedJournalException(final String message) {
    super(message);
  }

  public CorruptedJournalException(final Throwable cause) {
    super(cause);
  }

  public CorruptedJournalException(final String message, final Throwable cause) {
    super(message, cause);
  }

  /** A record the journal should contain reads back as the end of its written data. */
  public static final class MissingRecord extends CorruptedJournalException {

    private final long index;

    public MissingRecord(final long index, final String message) {
      super(message);
      this.index = index;
    }

    /** The index of the record that cannot be read. */
    public long index() {
      return index;
    }
  }
}
