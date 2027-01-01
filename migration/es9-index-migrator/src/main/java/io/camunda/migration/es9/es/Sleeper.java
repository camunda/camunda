/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import java.io.InterruptedIOException;
import java.time.Duration;
import org.jspecify.annotations.NullMarked;

/** Pauses between two polls; a seam so that tests do not have to wait. */
@NullMarked
@FunctionalInterface
public interface Sleeper {

  void sleep(Duration duration) throws InterruptedIOException;

  /** Blocks the thread. */
  static Sleeper real() {
    return duration -> {
      try {
        Thread.sleep(duration.toMillis());
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException("interrupted while waiting");
      }
    };
  }
}
