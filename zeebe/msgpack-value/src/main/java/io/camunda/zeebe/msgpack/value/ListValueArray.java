/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.msgpack.value;

import java.util.Iterator;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

final class ListValueArray<T> implements ValueArray<T> {

  private final List<T> elements;
  private final Supplier<T> factory;

  ListValueArray(final List<T> elements, final Supplier<T> factory) {
    this.elements = elements;
    this.factory = factory;
  }

  @Override
  public T add() {
    return add(elements.size());
  }

  @Override
  public T add(final int index) {
    final var element = factory.get();
    elements.add(index, element);
    return element;
  }

  @Override
  public T get(final int index) {
    return elements.get(index);
  }

  @Override
  public T remove(final int index) {
    return elements.remove(index);
  }

  @Override
  public int size() {
    return elements.size();
  }

  @Override
  public Stream<T> stream() {
    return elements.stream();
  }

  @Override
  public Iterator<T> iterator() {
    return elements.iterator();
  }
}
