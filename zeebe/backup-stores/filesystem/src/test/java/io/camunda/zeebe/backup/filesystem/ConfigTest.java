/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

public class ConfigTest {

  @TempDir private Path path;

  @Test
  void shouldReportConfiguredTransferLimit() {
    final var config =
        new FilesystemBackupConfig.Builder()
            .withBasePath(path.toString())
            .withMaxConcurrentTransfers(5)
            .build();
    final var store = new FilesystemBackupStore(config, Mockito.mock(ExecutorService.class));

    Assertions.assertThat(store.maxConcurrentObjectStoreRequests()).isEqualTo(5);
  }

  @Test
  void shouldRejectNonPositiveTransferLimit() {
    final var config = new FilesystemBackupConfig(path.toString(), 0);
    Assertions.assertThatThrownBy(() -> FilesystemBackupStore.validateConfig(config))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("maxConcurrentTransfers");
  }

  @Test
  void shouldFailDueToMissingBaseDir() {
    final FilesystemBackupConfig backupConfig = new FilesystemBackupConfig.Builder().build();

    Assertions.assertThatCode(
            () -> new FilesystemBackupStore(backupConfig, Mockito.mock(ExecutorService.class)))
        .hasMessage("Expected a basePath to be provided, but got [null]");
  }

  @Test
  void shouldFailDueToEmptyBaseDir() {
    final FilesystemBackupConfig backupConfig =
        new FilesystemBackupConfig.Builder().withBasePath("").build();

    Assertions.assertThatCode(
            () -> new FilesystemBackupStore(backupConfig, Mockito.mock(ExecutorService.class)))
        .hasMessage("Expected a basePath to be provided, but got []");
  }
}
