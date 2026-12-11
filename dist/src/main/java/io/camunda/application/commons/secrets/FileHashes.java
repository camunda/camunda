/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Hashes of the content of files, to notice a file replaced at the same path. */
final class FileHashes {

  private FileHashes() {}

  /**
   * Hashes each of the given files. A file that can't be read is reported to {@code onFailure}, and
   * keeps its hash in {@code previous}, if it has one.
   */
  static Map<Path, String> of(
      final Set<Path> files,
      final Map<Path, String> previous,
      final BiConsumer<Path, IOException> onFailure) {
    final Map<Path, String> hashes = new HashMap<>();
    for (final var file : files) {
      try {
        final var digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        hashes.put(file, HexFormat.of().formatHex(digest));
      } catch (final IOException e) {
        onFailure.accept(file, e);
        final var hash = previous.get(file);
        if (hash != null) {
          hashes.put(file, hash);
        }
      } catch (final NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }
    return hashes;
  }
}
