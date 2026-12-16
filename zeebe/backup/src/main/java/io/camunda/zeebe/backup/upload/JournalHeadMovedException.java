/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.journal.JournalReader;

/**
 * The journal no longer holds the next index to upload, e.g. because compaction moved its head past
 * it while uploading. The upload must resolve its start again instead of continuing from the new
 * head, which would silently skip the entries in between.
 */
final class JournalHeadMovedException extends RuntimeException {

  JournalHeadMovedException(final long expectedIndex, final long actualIndex) {
    super(
        "expected index %d but the journal continues at %d".formatted(expectedIndex, actualIndex),
        null,
        false,
        false);
  }

  /** Seeks to {@code index}, failing if the journal head moved past it. */
  static void seekExactly(final JournalReader reader, final long index) {
    final long nextIndex = reader.seek(index);
    if (nextIndex > index) {
      throw new JournalHeadMovedException(index, nextIndex);
    }
  }
}
