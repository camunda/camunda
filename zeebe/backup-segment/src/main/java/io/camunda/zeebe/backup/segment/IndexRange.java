/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

/** Inclusive non-negative journal index range {@code [first, last]}. */
public record IndexRange(long first, long last) {

  public IndexRange {
    if (first < 0 || first > last) {
      throw new IllegalArgumentException(
          "Expected 0 <= first <= last for index range, but got [%d, %d]".formatted(first, last));
    }
  }

  public boolean contains(final long index) {
    return index >= first && index <= last;
  }
}
