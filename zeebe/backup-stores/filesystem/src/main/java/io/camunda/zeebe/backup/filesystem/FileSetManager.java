/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.NamedFileSet;
import io.camunda.zeebe.backup.common.FileSet;
import io.camunda.zeebe.backup.common.FileSet.NamedFile;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.CopyOption;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class FileSetManager {

  private static final Logger LOGGER = LoggerFactory.getLogger(FileSetManager.class);

  private final Path contentsPath;
  private final Semaphore transferPermits;

  FileSetManager(final Path contentsPath, final Semaphore transferPermits) {
    this.transferPermits = transferPermits;
    this.contentsPath = contentsPath;
  }

  void save(final BackupIdentifier id, final String fileSetName, final NamedFileSet fileSet) {
    if (fileSet.namedFiles().isEmpty()) {
      return;
    }
    final var fileSetPath = fileSetPath(id, fileSetName);

    try {
      FileUtil.ensureDirectoryExists(fileSetPath);
    } catch (final IOException e) {
      throw new UncheckedIOException("Unable to create backup directory", e);
    }

    for (final var namedFile : fileSet.namedFiles().entrySet()) {
      final var sourceFileName = namedFile.getKey();
      final var sourceFilePath = namedFile.getValue();

      final var targetFilePath = fileSetPath.resolve(sourceFileName);
      try {
        copyAndFlush(sourceFilePath, targetFilePath);
      } catch (final IOException e) {
        throw new UncheckedIOException("Unable to copy file " + sourceFilePath, e);
      }
    }

    try {
      FileUtil.flushDirectory(fileSetPath);
    } catch (final IOException e) {
      throw new UncheckedIOException(
          "Unable to flush directory "
              + fileSetPath
              + " data might not be consistent on the filesystem. Backup should be restarted.",
          e);
    }
  }

  public void delete(final BackupIdentifier id, final String fileSetName) {
    final var fileSetPath = fileSetPath(id, fileSetName);
    // notExists() is false when existence cannot be determined, so access errors still propagate.
    if (Files.notExists(fileSetPath)) {
      return;
    }
    try {
      FileUtil.deleteFolder(fileSetPath);
      final var dirLimit = contentsPath.resolve(String.valueOf(id.partitionId()));
      final var parent =
          requireNonNull(
              fileSetPath.getParent(),
              () -> String.format("Parent directory of %s is null.", fileSetPath));
      FilesystemBackupStore.backtrackDeleteEmptyParents(parent, dirLimit);
    } catch (final NoSuchFileException e) {
      LOGGER.warn("Try to remove unknown fileset {} in backup {}", fileSetName, id);
    } catch (final IOException e) {
      throw new UncheckedIOException("Unable to delete directory " + fileSetPath, e);
    }
  }

  public NamedFileSet restore(
      final BackupIdentifier id,
      final String fileSetName,
      final FileSet fileSet,
      final Path targetFolder) {

    final var pathByName =
        fileSet.files().stream()
            .collect(Collectors.toMap(NamedFile::name, f -> targetFolder.resolve(f.name())));

    final Path fileSetPath = fileSetPath(id, fileSetName);
    for (final var entry : pathByName.entrySet()) {
      final var fileName = entry.getKey();
      final var filePath = entry.getValue();
      final var backupFilePath = fileSetPath.resolve(fileName);

      try {
        copyAndFlush(backupFilePath, filePath, StandardCopyOption.REPLACE_EXISTING);
      } catch (final IOException e) {
        throw new UncheckedIOException("Unable to restore file " + fileName, e);
      }
    }
    try {
      FileUtil.flushDirectory(targetFolder);
    } catch (final IOException e) {
      throw new UncheckedIOException(
          "Unable to flush directory "
              + targetFolder
              + ", the restored backup "
              + id
              + " may be incomplete and inconsistent!",
          e);
    }

    return new NamedFileSetImpl(pathByName);
  }

  private void copyAndFlush(final Path source, final Path target, final CopyOption... options)
      throws IOException {
    try {
      if (!transferPermits.tryAcquire(15, TimeUnit.SECONDS)) {
        LOGGER.warn("Still waiting for a filesystem backup transfer permit after 15 seconds");
        transferPermits.acquire();
      }
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      final var interrupted =
          new InterruptedIOException("Interrupted waiting for a file transfer permit");
      interrupted.initCause(e);
      throw interrupted;
    }
    try {
      Files.copy(source, target, options);
      FileUtil.flush(target);
    } finally {
      transferPermits.release();
    }
  }

  private Path fileSetPath(final BackupIdentifier id, final String fileSetName) {
    return contentsPath
        .resolve(String.valueOf(id.partitionId()))
        .resolve(String.valueOf(id.checkpointId()))
        .resolve(id.brokerId().id())
        .resolve(fileSetName);
  }
}
