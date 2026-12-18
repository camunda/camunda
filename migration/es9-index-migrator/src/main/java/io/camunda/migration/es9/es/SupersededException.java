/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import org.jspecify.annotations.NullMarked;

/**
 * Thrown when another pod holds the state document, or it is gone: this pod must stop at once and
 * change nothing.
 */
@NullMarked
public final class SupersededException extends RuntimeException {

  private final boolean sameJobOrMissing;
  private final String reason;

  public SupersededException(final boolean sameJobOrMissing, final String reason) {
    super(reason);
    this.sameJobOrMissing = sameJobOrMissing;
    this.reason = reason;
  }

  public String reason() {
    return reason;
  }

  /**
   * True when the newer holder belongs to this Job or the document is missing, so a retried pod can
   * carry on as the owner; false when another Job took over and retrying would only fight it.
   */
  public boolean sameJobOrMissing() {
    return sameJobOrMissing;
  }
}
