/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import org.jspecify.annotations.NullMarked;

/**
 * Thrown after a HOLD was set in the state document: the indices are in a state that only a human
 * can resolve, so the run stops without touching them further.
 */
@NullMarked
public final class HoldException extends RuntimeException {

  private final String reason;

  public HoldException(final String reason) {
    super(reason);
    this.reason = reason;
  }

  public String reason() {
    return reason;
  }
}
