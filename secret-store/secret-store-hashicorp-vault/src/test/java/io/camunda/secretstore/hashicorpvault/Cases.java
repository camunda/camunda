/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.function.ThrowingConsumer;

/** One reported test per case, so that the first failing case does not hide the others. */
final class Cases {

  private Cases() {}

  static <T> Stream<DynamicTest> each(final Stream<T> cases, final ThrowingConsumer<T> test) {
    return cases.map(
        value -> {
          final var text = String.valueOf(value);
          return dynamicTest(text.isBlank() ? "<blank>" : text, () -> test.accept(value));
        });
  }
}
