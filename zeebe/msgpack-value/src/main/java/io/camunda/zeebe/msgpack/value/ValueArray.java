/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.value;

import java.util.List;
import java.util.RandomAccess;
import java.util.function.Supplier;
import java.util.stream.Stream;

public interface ValueArray<T> extends Iterable<T>, RandomAccess {
  /**
   * Returns a view backed by the supplied list. Both add methods create an element with the factory
   * and insert it into the list. An unmodifiable list yields a read-only view.
   */
  static <T> ValueArray<T> wrap(final List<T> elements, final Supplier<T> factory) {
    return new ListValueArray<>(elements, factory);
  }

  T add();

  T add(final int index);

  /**
   * Returns the element at the given index.
   *
   * @throws IndexOutOfBoundsException if the index is out of range
   */
  T get(final int index);

  /**
   * Removes and returns the element at the given index; subsequent elements shift left.
   *
   * @throws IndexOutOfBoundsException if the index is out of range
   */
  T remove(final int index);

  int size();

  Stream<T> stream();
}
