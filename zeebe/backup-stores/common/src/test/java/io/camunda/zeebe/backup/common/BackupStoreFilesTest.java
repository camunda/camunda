/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class BackupStoreFilesTest {

  @TempDir private Path dir;

  @Test
  void shouldReplaceExistingTargetWhenMovingAtomically() throws IOException {
    // given
    final var temp = Files.write(dir.resolve("download.tmp"), new byte[] {1, 2});
    final var target = Files.write(dir.resolve("target"), new byte[] {9});

    // when
    BackupStoreFiles.moveAtomically(temp, target);

    // then
    assertThat(target).hasBinaryContent(new byte[] {1, 2});
    assertThat(temp).doesNotExist();
  }

  @Test
  void shouldDeleteTemporaryFileQuietly() throws IOException {
    // given
    final var temp = Files.write(dir.resolve("download.tmp"), new byte[] {1});

    // when
    BackupStoreFiles.deleteQuietly(temp);

    // then
    assertThat(temp).doesNotExist();
  }

  @Test
  void shouldIgnoreMissingOrUndeletableTemporaryFiles() throws IOException {
    // given
    final var nonEmptyDirectory = Files.createDirectory(dir.resolve("not-a-file"));
    Files.write(nonEmptyDirectory.resolve("child"), new byte[] {1});

    // when / then
    assertThatCode(
            () -> {
              BackupStoreFiles.deleteQuietly(dir.resolve("missing.tmp"));
              BackupStoreFiles.deleteQuietly(nonEmptyDirectory);
            })
        .doesNotThrowAnyException();
    assertThat(nonEmptyDirectory).exists();
  }
}
