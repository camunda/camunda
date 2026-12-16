/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import io.camunda.zeebe.journal.JournalReader;

/** A backup reader that defers rate limiting until the caller holds no frame permits. */
public interface PacedJournalReader extends JournalReader {
  /** Pays for reads since the last call without invalidating a borrowed record. */
  void settlePacing();

  static void settlePacing(final JournalReader reader) {
    if (reader instanceof final PacedJournalReader paced) {
      paced.settlePacing();
    }
  }
}
