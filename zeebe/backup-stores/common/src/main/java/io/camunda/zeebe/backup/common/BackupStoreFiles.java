/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/** Local file helpers for backup stores that download objects into a temporary file first. */
public final class BackupStoreFiles {

  private BackupStoreFiles() {}

  /**
   * Moves a fully downloaded temporary file to {@code target}, replacing it. The move is atomic
   * unless the filesystem does not support atomic moves.
   */
  public static void moveAtomically(final Path temp, final Path target) throws IOException {
    try {
      Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (final AtomicMoveNotSupportedException ignored) {
      Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  /** Deletes a temporary file if it exists, ignoring failures to do so. */
  public static void deleteQuietly(final Path temp) {
    try {
      Files.deleteIfExists(temp);
    } catch (final IOException ignored) {
      // best-effort temp cleanup
    }
  }
}
