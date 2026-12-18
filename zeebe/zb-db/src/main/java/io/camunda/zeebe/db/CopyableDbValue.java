/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db;

import org.jspecify.annotations.NullMarked;

/**
 * A value that can be held in memory without first writing its bytes. Both copy operations must
 * deep-copy all stored state, including unknown fields, just like a write followed by a wrap.
 *
 * <p>Once copied, the store never mutates the snapshot. Concurrent readers and the writer must be
 * able to copy and serialize it without changing it. {@link #getLength()} must validate the value
 * and return its exact encoded length without serializing it.
 *
 * @param <T> the concrete, final value class
 */
@NullMarked
public interface CopyableDbValue<T extends CopyableDbValue<T>> extends DbValue {
  T copy();

  void copyFrom(T source);
}
