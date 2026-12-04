/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.testkit.ObjectStoreContractTest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class FilesystemObjectStoreTest implements ObjectStoreContractTest {

  @TempDir private Path baseDir;
  private FilesystemBackupStore backupStore;

  @BeforeEach
  void setUp() {
    final var config =
        new FilesystemBackupConfig.Builder().withBasePath(baseDir.toString()).build();
    backupStore = new FilesystemBackupStore(config);
  }

  @AfterEach
  void tearDown() {
    backupStore.closeAsync().join();
  }

  @Override
  public ObjectStore store() {
    return backupStore.objectStore();
  }

  @Test
  void shouldHideUnfinishedTempFilesFromListing() throws IOException {
    final var prefix = "temp-test/";
    store().put(prefix + "visible", new byte[] {1, 2, 3});
    Files.write(baseDir.resolve(prefix + "partial.uuid.objectstore-tmp"), new byte[] {9});

    final var listed = store().list(prefix, null, 10);

    assertThat(listed).extracting(StoredObject::key).containsExactly(prefix + "visible");
  }
}
