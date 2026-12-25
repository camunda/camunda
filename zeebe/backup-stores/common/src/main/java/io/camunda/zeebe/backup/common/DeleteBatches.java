/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import io.camunda.zeebe.backup.api.ObjectStore;
import java.util.Collection;
import java.util.List;
import java.util.function.Consumer;

/** Validates the entire selection before submitting one provider-sized request at a time. */
public final class DeleteBatches {
  private DeleteBatches() {}

  public static void forEach(
      final Collection<String> keys, final int batchSize, final Consumer<List<String>> submit) {
    if (batchSize <= 0) {
      throw new IllegalArgumentException("Expected a positive batch size");
    }
    final var unique = keys.stream().distinct().toList();
    ObjectStore.validateKeys(unique);
    int start = 0;
    while (start < unique.size()) {
      final int end = start + Math.min(batchSize, unique.size() - start);
      submit.accept(unique.subList(start, end));
      start = end;
    }
  }
}
