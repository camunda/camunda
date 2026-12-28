/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.NamedFileSet;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.FileSet;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileSetManagerTest {

  @TempDir Path backupDir;

  @TempDir Path tempDir;
  private FileSetManager fileSetManager;
  private BackupIdentifier backupIdentifier;
  private FileSet fileSet;

  @BeforeEach
  void setUp() {

    // do not mock the backupIdentifier
    fileSetManager = new FileSetManager(backupDir, new Semaphore(1, true));
    backupIdentifier = new BackupIdentifierImpl(1337, 0, 42L);
    fileSet = mock(FileSet.class);
  }

  @Test
  void testSave() throws IOException {
    final Path filePath = tempDir.resolve("testFile.txt");
    Files.createFile(filePath);
    final var namedFileSet = new NamedFileSetImpl(Map.of("testFile.txt", filePath));

    final Path savedFilePath = backupDir.resolve("0/42/1337/fileSetName/testFile.txt");
    try (final var fileUtil = mockStatic(FileUtil.class, CALLS_REAL_METHODS)) {
      fileSetManager.save(backupIdentifier, "fileSetName", namedFileSet);

      assertThat(savedFilePath).exists();
      fileUtil.verify(() -> FileUtil.flush(savedFilePath));
    }
  }

  @Test
  void shouldKeepWaitingInterruptiblyAfterPermitTimeout() throws Exception {
    // given - time out immediately, then interrupt the continued wait
    final var permits = mock(Semaphore.class);
    doThrow(new InterruptedException()).when(permits).acquire();
    final var manager = new FileSetManager(backupDir, permits);
    final var files =
        new NamedFileSetImpl(Map.of("file", Files.createFile(tempDir.resolve("file"))));

    // when / then
    try {
      assertThatThrownBy(() -> manager.save(backupIdentifier, "files", files))
          .isInstanceOf(UncheckedIOException.class)
          .hasCauseInstanceOf(InterruptedIOException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
    verify(permits).tryAcquire(15, TimeUnit.SECONDS);
    verify(permits, never()).release();
  }

  @Test
  void testDelete() throws IOException {
    final Path fileSetPath = backupDir.resolve("0/42/1337/fileSetName");
    Files.createDirectories(fileSetPath);

    fileSetManager.delete(backupIdentifier, "fileSetName");

    assertThat(Files.exists(fileSetPath)).isFalse();
  }

  @Test
  void testDeleteNonExistingFile() {
    fileSetManager.delete(backupIdentifier, "nonExistingFileSet");
  }

  @Test
  void shouldFailDeleteWhenFileSetExistenceCannotBeDetermined() throws IOException {
    // given - the backup directory cannot be traversed, so the file set's existence is unknown
    final Path backupPath = backupDir.resolve("0/42/1337");
    Files.createDirectories(backupPath.resolve("fileSetName"));
    assumeThat(backupPath.getFileSystem().supportedFileAttributeViews()).contains("posix");
    final var originalPermissions = Files.getPosixFilePermissions(backupPath);
    Files.setPosixFilePermissions(backupPath, Set.of());
    try {
      assumeThat(Files.isReadable(backupPath)).as("not running with elevated privileges").isFalse();

      // when / then - the access error surfaces instead of reporting an already deleted file set
      assertThatThrownBy(() -> fileSetManager.delete(backupIdentifier, "fileSetName"))
          .isInstanceOf(UncheckedIOException.class);
    } finally {
      Files.setPosixFilePermissions(backupPath, originalPermissions);
    }
    assertThat(backupPath.resolve("fileSetName")).exists();
  }

  @Test
  void testRestore() throws IOException {
    final Path backupFilePath = backupDir.resolve("0/42/1337/fileSetName/testFile.txt");
    Files.createDirectories(backupFilePath.getParent());
    Files.createFile(backupFilePath);
    when(fileSet.files()).thenReturn(List.of(new FileSet.NamedFile("testFile.txt")));

    final Path targetFolder = tempDir.resolve("restoreTarget");
    Files.createDirectories(targetFolder);

    final Path restoredFilePath = targetFolder.resolve("testFile.txt");
    try (final var fileUtil = mockStatic(FileUtil.class, CALLS_REAL_METHODS)) {
      final NamedFileSet restoredFileSet =
          fileSetManager.restore(backupIdentifier, "fileSetName", fileSet, targetFolder);

      assertThat(restoredFilePath).exists();
      assertThat(restoredFileSet.namedFiles()).containsEntry("testFile.txt", restoredFilePath);
      fileUtil.verify(() -> FileUtil.flush(restoredFilePath));
    }
  }
}
