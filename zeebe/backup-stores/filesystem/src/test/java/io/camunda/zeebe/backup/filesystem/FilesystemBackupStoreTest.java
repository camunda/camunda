/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import io.camunda.zeebe.backup.common.BackupStorePaths;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class FilesystemBackupStoreTest {

  @TempDir Path backupDir;
  private FilesystemBackupStore store;

  @BeforeEach
  void setUp() {
    store =
        new FilesystemBackupStore(
            new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build(),
            Executors.newVirtualThreadPerTaskExecutor());
  }

  @AfterEach
  void tearDown() throws Exception {
    if (supportsPosixPermissions() && Files.exists(metadataDirectory())) {
      Files.setPosixFilePermissions(
          metadataDirectory(), PosixFilePermissions.fromString("rwxr-xr-x"));
    }
    store.closeAsync().join();
  }

  @Test
  void shouldKeepPreviousMetadataReadableWhenReplacingItFailsAndInstallTheRetry() throws Exception {
    // given
    final var previous = "{\"version\":1,\"checkpoints\":[1]}".getBytes(StandardCharsets.UTF_8);
    final var next = "{\"version\":1,\"checkpoints\":[1,2]}".getBytes(StandardCharsets.UTF_8);
    assumeThat(supportsPosixPermissions())
        .describedAs("the test revokes write access with POSIX permissions")
        .isTrue();
    store.storeBackupMetadata(1, previous).join();
    Files.setPosixFilePermissions(
        metadataDirectory(), PosixFilePermissions.fromString("r-xr-xr-x"));
    assumeThat(Files.isWritable(metadataDirectory()))
        .describedAs("a read-only directory only rejects writes when not running as root")
        .isFalse();

    // when
    final var failedWrite = store.storeBackupMetadata(1, next);

    // then
    assertThat(failedWrite).failsWithin(Duration.ofSeconds(10));
    assertThat(store.loadBackupMetadata(1).join())
        .hasValueSatisfying(stored -> assertThat(stored).containsExactly(previous));

    // when
    Files.setPosixFilePermissions(
        metadataDirectory(), PosixFilePermissions.fromString("rwxr-xr-x"));
    store.storeBackupMetadata(1, next).join();

    // then - only the metadata file remains, holding the retried content
    assertThat(store.loadBackupMetadata(1).join())
        .hasValueSatisfying(stored -> assertThat(stored).containsExactly(next));
    try (final var files = Files.list(metadataDirectory())) {
      assertThat(files)
          .extracting(path -> path.getFileName().toString())
          .containsExactly(BackupStorePaths.METADATA_OBJECT_NAME);
    }
  }

  @Test
  void shouldCreateMissingMetadataDirectories() {
    // given
    final var content = "{\"version\":1}".getBytes(StandardCharsets.UTF_8);

    // when
    store.storeBackupMetadata(2, content).join();

    // then
    assertThat(store.loadBackupMetadata(2).join())
        .hasValueSatisfying(stored -> assertThat(stored).containsExactly(content));
  }

  private boolean supportsPosixPermissions() throws IOException {
    return Files.getFileStore(backupDir).supportsFileAttributeView(PosixFileAttributeView.class);
  }

  private Path metadataDirectory() {
    return backupDir.resolve(BackupStorePaths.METADATA_DIRECTORY_NAME).resolve("1");
  }
}
