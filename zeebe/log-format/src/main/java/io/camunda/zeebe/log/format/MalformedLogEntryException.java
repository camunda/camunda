/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.log.format;

/** The bytes given to a log reader are not a valid entry of a partition's replicated log. */
public final class MalformedLogEntryException extends RuntimeException {

  public MalformedLogEntryException(final String message) {
    super(message);
  }

  public MalformedLogEntryException(final String message, final Throwable cause) {
    super(message, cause);
  }
}
