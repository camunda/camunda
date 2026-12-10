/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.job;

import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Identifies the job worker instance which sent an activation request: the id the worker generated
 * and the principal it authenticated as. A cancellation only completes requests of the same
 * instance, so a caller can't cancel the requests of another principal, even with a known id.
 */
@NullMarked
public record WorkerInstance(String id, String principal) {

  private static final char SEPARATOR = '\n';

  public WorkerInstance {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(principal, "principal");
  }

  /** Encodes the instance for a broadcast; the id can't contain the separator. */
  String encode() {
    return id + SEPARATOR + principal;
  }

  static @Nullable WorkerInstance decode(final String encoded) {
    final int separator = encoded.indexOf(SEPARATOR);
    if (separator < 0) {
      return null;
    }
    return new WorkerInstance(encoded.substring(0, separator), encoded.substring(separator + 1));
  }
}
